package org.ihtsdo.termserver.scripting.delta;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.zip.ZipInputStream;

import org.apache.commons.lang.StringUtils;
import org.ihtsdo.otf.rest.client.authoringservices.AuthoringServicesClient;
import org.ihtsdo.otf.rest.client.terminologyserver.pojo.Component;
import org.ihtsdo.otf.rest.client.terminologyserver.pojo.Component.ComponentType;
import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.otf.utils.FileUtils;
import org.ihtsdo.otf.rest.client.terminologyserver.pojo.ComponentAnnotationEntry;
import org.ihtsdo.otf.rest.client.terminologyserver.pojo.RefsetMember;
import org.ihtsdo.termserver.scripting.AxiomUtils;
import org.ihtsdo.termserver.scripting.IdGenerator;
import org.ihtsdo.termserver.scripting.TermServerScript;
import org.ihtsdo.termserver.scripting.domain.*;
import org.ihtsdo.termserver.scripting.snapshot.ArchiveImporter;
import org.ihtsdo.termserver.scripting.util.SnomedUtils;
import org.snomed.module.storage.ModuleMetadata;
import org.snomed.otf.scheduler.domain.JobRun;


import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public abstract class DeltaGenerator extends TermServerScript {

	protected static final Logger LOGGER = LoggerFactory.getLogger(DeltaGenerator.class);

	protected String outputDirName = "output";
	private String baseOutputDirName;
	protected String packageRoot;
	protected String today = new SimpleDateFormat("yyyyMMdd").format(new Date());
	protected String packageDir;
	protected String conDeltaFilename;
	protected String relDeltaFilename;
	protected String relConcreteDeltaFilename;
	protected String attribValDeltaFilename;
	protected String assocDeltaFilename;
	protected String owlDeltaFilename;
	protected String sRelDeltaFilename;
	protected String descDeltaFilename;
	protected String textDfnDeltaFilename;
	protected String langDeltaFilename;
	protected String altIdDeltaFilename;
	protected String compAnnotDeltaFilename;
	protected String simpleMapDeltaFilename;
	protected String simpleRefsetDeltaFilename;
	protected String refsetDescriptorDeltaFilename;
	protected String edition = "INT";
	
	protected String eclSubset = null;
	protected String baseStorageDirectory = null;
	
	protected String languageCode = "en";
	protected boolean isExtension = false;
	protected boolean newIdsRequired = true;
	protected Set<String> sourceModuleIds = new HashSet<>();
	protected String nameSpace="0";
	protected String targetModuleId = SCTID_CORE_MODULE;
	private ModuleMetadata packageMetadata;

	protected static final String ZIP_EXTENSION = ".zip";
	protected static final String BASE_STORAGE_DIRECTORY_ARG = "--baseStorageDir";
	private static final String CODE_SYSTEM_PREFIX = "SNOMEDCT-";
	protected String[] targetLangRefsetIds = new String[] { "900000000000508004",   //GB
															"900000000000509007" }; //US

	protected String[] conHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,"definitionStatusId"};
	protected String[] descHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,"conceptId","languageCode",COL_TYPE_ID,"term","caseSignificanceId"};
	protected String[] relHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,"sourceId","destinationId","relationshipGroup",COL_TYPE_ID,"characteristicTypeId","modifierId"};
	protected String[] relConcreteHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,"sourceId","value","relationshipGroup",COL_TYPE_ID,"characteristicTypeId","modifierId"};
	protected String[] langHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,COL_REFSET_ID,COL_REFERENCED_COMPONENT_ID,"acceptabilityId"};
	protected String[] attribValHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,COL_REFSET_ID,COL_REFERENCED_COMPONENT_ID,"valueId"};
	protected String[] assocHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,COL_REFSET_ID,COL_REFERENCED_COMPONENT_ID,"targetComponentId"};
	protected String[] owlHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,COL_REFSET_ID,COL_REFERENCED_COMPONENT_ID,"owlExpression"};
	protected String[] altIdHeader = new String[] {"alternateIdentifier",COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,"identifierSchemeId",COL_REFERENCED_COMPONENT_ID};
	protected String[] compAnnotHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,COL_REFSET_ID,COL_REFERENCED_COMPONENT_ID,"languageDialectCode",COL_TYPE_ID,"value"};
	protected String[] simpleMapHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,COL_REFSET_ID,COL_REFERENCED_COMPONENT_ID,"mapTarget"};
	protected String[] simpleRefsetHeader = new String[] {"id","effectiveTime","active","moduleId","refsetId","referencedComponentId"};
	protected String[] refsetDescriptorHeader = new String[] {COL_ID,COL_EFFECTIVE_TIME,COL_ACTIVE,COL_MODULE_ID,COL_REFSET_ID,COL_REFERENCED_COMPONENT_ID,"attributeDescription","attributeType","attributeOrder"};

	protected IdGenerator conIdGenerator;
	protected IdGenerator descIdGenerator;
	protected IdGenerator relIdGenerator;
	
	protected Map<ComponentType, String> fileMap = new HashMap<>();
	
	protected boolean batchDelimitersDetected = false;
	protected int archivesCreated = 0;
	private File lastArchiveCreated = null;
	protected int conceptsInLastBatch = 0;

	private boolean dryRunOutputAttemptWarningGiven = false;

	//Generic tally of concepts actually written to RF2, for callers (including utility classes that hold
	//a reference to us as "parent") that write a concept themselves rather than relying on
	//outputModifiedComponents' isModified() scan.  Call recordConceptWritten() at the point of writing,
	//whatever that point turns out to be, and resetConceptsWrittenCount() once the count has been reported.
	public void recordConceptWritten() {
		conceptsInLastBatch++;
	}

	public void resetConceptsWrittenCount() {
		conceptsInLastBatch = 0;
	}

	@Override
	protected void init (String[] args) throws TermServerScriptException {
		//We definitely need to finish saving a snapshot to disk before we start making changes
		//Otherwise if we run multiple times, we'll pick up changes from a previous run.
		ArchiveImporter.setRunAsynchronously(false);
		initialiseDeltaGeneratorSpecifics(args);
		
		super.init(args);
		if (!dryRun) {
			initialiseOutputDirectory();
		} else {
			LOGGER.info("Dry run, no output expected");
		}
	}
	
	public void initialiseDeltaGeneratorSpecifics(String[] args) throws TermServerScriptException {
		for (int x=0; x<args.length; x++) {
			if (args[x].equals("-nS")) {
				nameSpace = args[++x];
			}
			if (args[x].equals("-m")) {
				sourceModuleIds = Set.of(args[++x].split(","));
				targetModuleId = sourceModuleIds.iterator().next();
			}
			if (args[x].equals("-iC")) {
				conIdGenerator = initialiseIdGenerator(args[++x], PartitionIdentifier.CONCEPT);
			}
			if (args[x].equals("-iD")) {
				descIdGenerator = initialiseIdGenerator(args[++x], PartitionIdentifier.DESCRIPTION);
			}
			if (args[x].equals("-iR")) {
				relIdGenerator = initialiseIdGenerator(args[++x], PartitionIdentifier.RELATIONSHIP);
			}
			if (args[x].equals("-e")) {
				eclSubset = args[++x];
			}
			if (args[x].equals(BASE_STORAGE_DIRECTORY_ARG)) {
				baseStorageDirectory = args[++x];
			}
			if (args[x].equals("--patchET")) {
				getRF2Manager().setPatchEffectiveTime(args[++x]);
			}
		}
	}

	public IdGenerator getConIdGenerator() {
		return conIdGenerator;
	}

	public List<Concept> getProximalPrimitiveParents(Concept c) throws TermServerScriptException {
		return determineProximalPrimitiveParents(c);
	}

	public IdGenerator getDescIdGenerator() {
		return descIdGenerator;
	}

	public IdGenerator getRelIdGenerator() {
		return relIdGenerator;
	}
	
	protected IdGenerator initialiseIdGenerator(File file, PartitionIdentifier partition, String namespace) throws TermServerScriptException {
		IdGenerator idGenerator = initialiseIdGenerator(file, partition);
		idGenerator.setNamespace(namespace);
		return idGenerator;
	}
	
	protected IdGenerator initialiseIdGenerator(File file, PartitionIdentifier partition) throws TermServerScriptException {
		String filePath = file == null ? "dummy" : file.getAbsolutePath();
		return initialiseIdGenerator(filePath, partition);
	}
	
	protected IdGenerator initialiseIdGenerator(String filePath, PartitionIdentifier partition) throws TermServerScriptException {
		//We'll tell the generator which class it's being used with, to prevent confusion between successive runs
		//of different transformations
		String runId = this.getReportName();
		IdGenerator idGenerator = IdGenerator.initiateIdGenerator(filePath, partition, runId);
		idGenerator.setNamespace(nameSpace);
		idGenerator.isExtension(isExtension);
		return idGenerator;
	}

	protected void initialiseOutputDirectory() {
		if (isDryRun()) {
			LOGGER.debug("Skipping initialisation of output directory due to running in dry run mode");
			return;
		}
		//Don't add to previously exported data.  Always increment from the original base name,
		//rather than the (possibly already incremented) outputDirName from a prior call, otherwise
		//repeated calls within the same run compound suffixes eg output_1_1_1
		if (baseOutputDirName == null) {
			baseOutputDirName = outputDirName;
		}
		try {
			File outputDir = FileUtils.createDirectoryOrIncrement(new File(baseOutputDirName));
			outputDirName = outputDir.getName();
		} catch (IOException e) {
			throw new IllegalStateException("Failed to create output directory based on " + baseOutputDirName, e);
		}
		packageRoot = outputDirName + File.separator + "SnomedCT_RF2Release_" + edition +"_";
		packageDir = packageRoot + today + File.separator;
		LOGGER.info("Outputting data to {}", packageDir);
	}

	/**
	 * Creates the current output archive (unless dry run), reinitialises the output directory
	 * and file headers ready for the next batch, and marks all components clean.
	 */
	protected void rotateOutputArchive(boolean outputModifiedComponents, int conceptsOutput) throws TermServerScriptException {
		if (!dryRun) {
			createOutputArchive(outputModifiedComponents, conceptsOutput);
			initialiseOutputDirectory();
			initialiseFileHeaders();
		}
		gl.setAllComponentsClean();
	}

	@Override
	protected void checkSettingsWithUser(JobRun jobRun) throws TermServerScriptException {
		super.checkSettingsWithUser(jobRun);

		determineMostLikelySourceModuleFromProject();
		if (sourceModuleIds.isEmpty()) {
			sourceModuleIds = Set.of(SCTID_CORE_MODULE, SCTID_MODEL_MODULE);
		}

		checkSourceAndTargetModulesWithUser();
		checkDependencySettingsWithUser();
		if (newIdsRequired && descIdGenerator == null && relIdGenerator == null && conIdGenerator == null) {
			throw new TermServerScriptException("Command line arguments must supply a list of available sctid using the -iC/D/R option, or specify newIdsRequired=false");
		}
	}

	@Override
	public void copyScriptState(TermServerScript clone) {
		this.edition = "INT";
		super.copyScriptState(clone);
	}

	private void determineMostLikelySourceModuleFromProject() throws TermServerScriptException {
		//If we're working in an extension and the source modules haven't been set, suggest
		//the default module for that project
		if (projectName.startsWith("MAIN/SNOMEDCT-")) {
			//In this case we're running at the code system level, so we can recover metadata
			//from the branch
			tsClient = createTSClient(url, authenticatedCookie);
			Branch branch = tsClient.getBranch(projectName);
			sourceModuleIds.add(branch.getMetadata().getDefaultModuleId());
			if (branch.getMetadata().getExpectedExtensionModules() != null) {
				sourceModuleIds.addAll(branch.getMetadata().getExpectedExtensionModules());
			}
		} else if (projectName.endsWith(ZIP_EXTENSION)) {
			determineSettingsFromPackageMetadata();
		} else if (sourceModuleIds.isEmpty()){
			try{
				scaClient = new AuthoringServicesClient(url, authenticatedCookie);
				//MAIN is not a project, but we know what the default module is
				if (projectName.equalsIgnoreCase("MAIN")) {
					sourceModuleIds = Set.of(INTERNATIONAL_MODULES);
				} else {
					project = scaClient.getProject(projectName);
					if (project.getBranchPath().contains(CODE_SYSTEM_PREFIX)
							&& project.getMetadata() != null) {
						sourceModuleIds.add(project.getMetadata().getDefaultModuleId());
						if (project.getMetadata().getExpectedExtensionModules() != null) {
							sourceModuleIds.addAll(project.getMetadata().getExpectedExtensionModules());
						}
					}
				}
			} catch (Exception e) {
				LOGGER.error("Failed to retrieve project metadata for {}", projectName, e);
			}
		}
	}

	private void determineSettingsFromPackageMetadata() {
		//If the MSC knows this package, its metadata gives us the modules, edition and dependencies
		packageMetadata = getArchiveManager().findPublishedPackageMetadata(this, projectName).orElse(null);
		if (packageMetadata == null) {
			return;
		}
		if (sourceModuleIds.isEmpty() && packageMetadata.getCompositionModuleIds() != null) {
			sourceModuleIds = new LinkedHashSet<>(packageMetadata.getCompositionModuleIds());
			targetModuleId = packageMetadata.getIdentifyingModuleId();
		}
		String codeSystem = packageMetadata.getCodeSystemShortName();
		if (codeSystem != null) {
			edition = codeSystem.startsWith(CODE_SYSTEM_PREFIX) ? codeSystem.substring(CODE_SYSTEM_PREFIX.length()) : "INT";
		}
	}

	/**
	 * Override to return false where the script must keep each component in its existing module, eg reasserting
	 */
	protected boolean isModuleChangeAllowed() {
		return true;
	}

	/**
	 * The target module offered as the default when asking the user, eg core for promotion to the International Edition
	 */
	protected String getProposedTargetModuleId() {
		return targetModuleId;
	}

	/**
	 * If no namespace has been specified, but we know we're working with an extension module,
	 * then that module's SCTID tells us the namespace
	 */
	protected void determineNamespaceFromModules() {
		if (!nameSpace.equals("0")) {
			return;
		}
		List<String> candidateModules = new ArrayList<>();
		candidateModules.add(targetModuleId);
		candidateModules.addAll(sourceModuleIds);
		candidateModules.stream()
				.filter(Objects::nonNull)
				.map(SnomedUtils::getNamespace)
				.filter(ns -> !ns.equals("0"))
				.findFirst()
				.ifPresent(ns -> nameSpace = ns);
	}

	private void checkSourceAndTargetModulesWithUser() throws TermServerScriptException {
		determineNamespaceFromModules();
		print("Targeting which namespace? [" + nameSpace + "]: ");
		String response = STDIN.nextLine().trim();
		if (!response.isEmpty()) {
			nameSpace = response;
		}

		print("Considering which source moduleId(s)? [" + StringUtils.join(sourceModuleIds, ",") + "]: ");
		response = STDIN.nextLine().trim();
		if (!response.isEmpty()) {
			sourceModuleIds = Set.of(response.split(COMMA));
		}

		//Are we targeting a namespace that indicates we're doing an extract without shifting the source module?
		String firstSourceModule = sourceModuleIds.iterator().next();
		if (nameSpace.length() > 4 && firstSourceModule.contains(nameSpace)) {
			println("Target namespace indicates that we're keeping the source module the same.");
			targetModuleId = firstSourceModule;
		} else if (!isModuleChangeAllowed()) {
			targetModuleId = sourceModuleIds.contains(targetModuleId) ? targetModuleId : firstSourceModule;
			println("Components will keep their existing module, target module: " + targetModuleId);
		} else {
			targetModuleId = getProposedTargetModuleId();
			print("Outputting with what targetModule? [" + targetModuleId + "]: ");
			response = STDIN.nextLine().trim();
			if (!response.isEmpty()) {
				targetModuleId = response;
			}
		}

		print("Targeting which language code? [" + languageCode + "]: ");
		response = STDIN.nextLine().trim();
		if (!response.isEmpty()) {
			languageCode = response;
		}

		String langRefsetIdStr = StringUtils.join(targetLangRefsetIds, ",");
		print("Targeting which language refset(s)? [" + langRefsetIdStr + "]: ");
		response = STDIN.nextLine().trim();
		if (!response.isEmpty()) {
			targetLangRefsetIds = response.split(COMMA);
		}

		print("What's the Edition? [" + edition + "]: ");
		response = STDIN.nextLine().trim();
		if (!response.isEmpty()) {
			edition = response;
		}

		if (sourceModuleIds.isEmpty() || targetLangRefsetIds  == null) {
			String msg = "Require both moduleId and langRefset Id to be specified (-m -l parameters)";
			throw new TermServerScriptException(msg);
		}
	}

	private void checkDependencySettingsWithUser() {
		boolean dependencySpecified = (getDependencyArchives() != null);
		if (packageMetadata != null) {
			List<String> dependencies = packageMetadata.getDependencies() == null ? List.of() :
					packageMetadata.getDependencies().stream().map(ModuleMetadata::getFilename).toList();
			println("MSC metadata: " + projectName + " depends on " + dependencies);
		} else if (projectName != null && projectName.endsWith(ZIP_EXTENSION)) {
			String choice = dependencySpecified? "Y":"N";
			if (!dependencySpecified) {
				println("Is " + projectName + " an extension that requires a dependant edition(s) to be loaded first?");
				print("Choice Y/N [N]: ");
				choice = STDIN.nextLine().trim();
			}

			if (!choice.isEmpty() && choice.equalsIgnoreCase("Y")) {
				print("Please enter the name of a dependent release archive (in releases or S3) [" + getDependencyArchives() + "]: ");
				String response = STDIN.nextLine().trim();
				if (!response.isEmpty()) {
					setDependencyArchives(List.of(response));
				}
			}
		}
	}

	public void postInit(String googleFolder, String[] tabNames, String[] columnHeadings) throws TermServerScriptException {
		super.postInit(googleFolder, tabNames, columnHeadings, false);
		if (!dryRun) {
			initialiseFileHeaders();
		} else {
			LOGGER.warn("Dry run enabled - do not attempt to write to files.");
		}
	}

	@Override
	public void postInit() throws TermServerScriptException {
		postInit(GFOLDER_ADHOC_UPDATES);
	}

	public void postInit(String googleFolder) throws TermServerScriptException {
		String[] columnHeadings = new String[]{
			"SCTID, FSN, SemTag, Severity, Action, Details," + additionalReportColumns
		};
		
		String[] tabNames = new String[]{
			"Delta Records Created"
		};
		postInit(googleFolder, tabNames, columnHeadings);
	}

	@Override
	public void finish() {
		try {
			super.finish();
		} catch (Exception e) {
			LOGGER.error("Failed to flush files.", e);
		}
		closeIdGenerators();
	}
	
	protected void closeIdGenerators() {
		try {
			if (conIdGenerator != null) {
				conIdGenerator.finish();
			}
			if (descIdGenerator != null) {
				descIdGenerator.finish();
			}
			if (relIdGenerator != null) {
				relIdGenerator.finish();
			}
		} catch (FileNotFoundException e) {
			LOGGER.error("Failed to close id generators", e);
		}
	}

	protected void initialiseFileHeaders() throws TermServerScriptException {
		if (isDryRun()) {
			return;
		}
		LOGGER.info("Initializing file headers in {}", packageDir);

		String termDir = packageDir +"Delta/Terminology/";
		String refDir =  packageDir +"Delta/Refset/";
		conDeltaFilename = termDir + "sct2_Concept_Delta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.CONCEPT, conDeltaFilename);
		writeToRF2File(conDeltaFilename, conHeader);
		
		relDeltaFilename = termDir + "sct2_Relationship_Delta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.INFERRED_RELATIONSHIP, relDeltaFilename);
		writeToRF2File(relDeltaFilename, relHeader);

		relConcreteDeltaFilename = termDir + "sct2_RelationshipConcreteValues_Delta_"+edition+"_" + today + ".txt";
		writeToRF2File(relConcreteDeltaFilename, relConcreteHeader);

		sRelDeltaFilename = termDir + "sct2_StatedRelationship_Delta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.STATED_RELATIONSHIP, sRelDeltaFilename);
		writeToRF2File(sRelDeltaFilename, relHeader);
		
		descDeltaFilename = termDir + "sct2_Description_Delta-"+languageCode+"_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.DESCRIPTION, descDeltaFilename);
		writeToRF2File(descDeltaFilename, descHeader);
		
		textDfnDeltaFilename = termDir + "sct2_TextDefinition_Delta-"+languageCode+"_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.TEXT_DEFINITION, textDfnDeltaFilename);
		writeToRF2File(textDfnDeltaFilename, descHeader);
		
		owlDeltaFilename = termDir + "sct2_sRefset_OWLExpressionDelta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.AXIOM, owlDeltaFilename);
		writeToRF2File(owlDeltaFilename, owlHeader);
		
		altIdDeltaFilename = termDir + "sct2_Identifier_Delta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.ALTERNATE_IDENTIFIER, altIdDeltaFilename);
		writeToRF2File(altIdDeltaFilename, altIdHeader);
		
		langDeltaFilename = refDir + "Language/der2_cRefset_LanguageDelta-"+languageCode+"_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.LANGREFSET, langDeltaFilename);
		writeToRF2File(langDeltaFilename, langHeader);

		simpleMapDeltaFilename = refDir + "Content/der2_sRefset_SimpleMapDelta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.SIMPLE_MAP, simpleMapDeltaFilename);
		writeToRF2File(simpleMapDeltaFilename, simpleMapHeader);

		simpleRefsetDeltaFilename = refDir + "Content/der2_Refset_SimpleRefsetDelta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.SIMPLE_REFSET_MEMBER, simpleRefsetDeltaFilename);
		writeToRF2File(simpleRefsetDeltaFilename, simpleRefsetHeader);

		refsetDescriptorDeltaFilename = refDir + "Metadata/der2_cciRefset_RefsetDescriptorDelta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.REFSET_DESCRIPTOR, refsetDescriptorDeltaFilename);
		writeToRF2File(refsetDescriptorDeltaFilename, refsetDescriptorHeader);
		
		attribValDeltaFilename = refDir + "Content/der2_cRefset_AttributeValueDelta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.ATTRIBUTE_VALUE, attribValDeltaFilename);
		writeToRF2File(attribValDeltaFilename, attribValHeader);
		
		assocDeltaFilename = refDir + "Content/der2_cRefset_AssociationDelta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.HISTORICAL_ASSOCIATION, assocDeltaFilename);
		writeToRF2File(assocDeltaFilename, assocHeader);

		compAnnotDeltaFilename = refDir + "Metadata/der2_scsRefset_ComponentAnnotationStringValueDelta_"+edition+"_" + today + ".txt";
		fileMap.put(ComponentType.COMPONENT_ANNOTATION, compAnnotDeltaFilename);
		writeToRF2File(compAnnotDeltaFilename, compAnnotHeader);
	}
	
	protected int outputModifiedComponents(boolean alwaysCheckSubComponents) throws TermServerScriptException {
		LOGGER.info("Outputting RF2 of modified concepts to directory /{}...", outputDirName);
		int conceptsOutput = 0;
		for (Concept thisConcept : gl.getAllConcepts()) {
			try {
				if (thisConcept.isModified() && outputRF2(thisConcept, alwaysCheckSubComponents)) {
					conceptsOutput++;
				}
			} catch (TermServerScriptException e) {
				report(thisConcept, null, Severity.CRITICAL, ReportActionType.API_ERROR, "Exception while processing: " + e.getMessage() + " : " + SnomedUtils.getStackTrace(e));
			}
		}
		//We don't always wait and detect modified components.   Some scripts output the full concept as they go along
		//So it's OK for this number to be 0.   We have another count that tracks the concepts in each archive, so
		//we don't need to output in this case
		if (conceptsOutput > 0) {
			LOGGER.info("{} modified concepts output to RF2", conceptsOutput);
		}
		return conceptsOutput;
	}
	
	public void outputRF2(ComponentType componentType, String[] columns) throws TermServerScriptException {
		String fileName = fileMap.get(componentType);
		writeToRF2File(fileName, columns);
	}

	protected boolean outputRF2(Description d) throws TermServerScriptException {
		boolean componentOutput = false;
		if (d.isDirty()) {
			writeToRF2File(descDeltaFilename, d.toRF2());
			d.setClean();
			componentOutput = true;
		}
		//Does this component itself have an associated annotations?
		outputComponentAnnotations(d);

		for (LangRefsetEntry lang : d.getLangRefsetEntries()) {
			if (lang.isDirty()) {
				writeToRF2File(langDeltaFilename, lang.toRF2());
				lang.setClean();
				componentOutput = true;
			}
			//Does this component itself have an associated annotations?
			outputComponentAnnotations(lang);
		}
		for (InactivationIndicatorEntry i : d.getInactivationIndicatorEntries()) {
			if (i.isDirty()) {
				writeToRF2File(attribValDeltaFilename, i.toRF2());
				i.setClean();
				componentOutput = true;
			}
			//Does this component itself have an associated annotations?
			outputComponentAnnotations(i);
		}
		for (AssociationEntry a : d.getAssociationEntries()) {
			if (a.isDirty()) {
				writeToRF2File(assocDeltaFilename, a.toRF2());
				a.setClean();
				componentOutput = true;
			}
			//Does this component itself have an associated annotations?
			outputComponentAnnotations(a);
		}
		for (RefsetMember rm : d.getOtherRefsetMembers()) {
			componentOutput |= outputRF2(rm);
		}
		return componentOutput;
	}

	protected boolean outputRF2(Relationship r) throws TermServerScriptException {
		boolean componentOutput = false;
		if (r.isDirty()) {
			if (r.isConcrete()) {
				writeToRF2File(relConcreteDeltaFilename, r.toRF2());
			} else if (r.getCharacteristicType() == CharacteristicType.STATED_RELATIONSHIP) {
				writeToRF2File(sRelDeltaFilename, r.toRF2());
			} else {
				writeToRF2File(relDeltaFilename, r.toRF2());
			}
			componentOutput = true;
			r.setClean();
		}
		//Does this component itself have an associated annotations?
		componentOutput |= outputComponentAnnotations(r);
		return componentOutput;
	}
	
	protected boolean outputRF2(InactivationIndicatorEntry i) throws TermServerScriptException {
		if (i.isDirty()) {
			writeToRF2File(attribValDeltaFilename, i.toRF2());
			i.setClean();
		}
		//Does this component itself have an associated annotations?
		outputComponentAnnotations(i);
		return i.isDirty();
	}

	private boolean outputComponentAnnotations(Component c) throws TermServerScriptException {
		boolean componentOutput = false;
		for (ComponentAnnotationEntry cae: c.getComponentAnnotationEntries()) {
			componentOutput |= outputRF2(cae);
		}
		return componentOutput;
	}

	protected boolean outputRF2(AssociationEntry h) throws TermServerScriptException {
		boolean componentOutput = false;
		if (h.isDirty()) {
			writeToRF2File(assocDeltaFilename, h.toRF2());
			componentOutput = true;
			h.setClean();
		}
		//Does this component itself have an associated annotations?
		outputComponentAnnotations(h);
		return componentOutput;
	}

	Set<String> axiomsOutput = new HashSet<>();
	protected boolean outputRF2(AxiomEntry a) throws TermServerScriptException {
		boolean componentOutput = false;
		if (a.isDirty()) {
			//Have we seen this axiom before?
			if (axiomsOutput.contains(a.getId())) {
				throw new IllegalStateException("Axiom entry already output during this execution.");
			} else{
				axiomsOutput.add(a.getId());
			}
			writeToRF2File(owlDeltaFilename, a.toRF2());
			a.setClean();
			componentOutput = true;
		}
		//Does this component itself have an associated annotations?
		outputComponentAnnotations(a);
		return componentOutput;
	}

	protected boolean outputRF2(ComponentAnnotationEntry cae) throws TermServerScriptException {
		boolean componentOutput = false;
		if (cae.isDirty() && !dryRun) {
			writeToRF2File(compAnnotDeltaFilename, cae.toRF2());
			cae.setClean();
			componentOutput = true;
		}
		//Does this component itself have an associated annotations?
		//This will be an annotation on an annotation - MCHMOOS

		outputComponentAnnotations(cae);
		return componentOutput;
	}
	
	public boolean outputRF2(Concept c, boolean checkAllComponents) throws TermServerScriptException {
		if (dryRun) {
			if (!dryRunOutputAttemptWarningGiven) {
				LOGGER.warn("Attempted to output RF2, but running in Dry Run mode.  Skipping. Won't alert again.");
				dryRunOutputAttemptWarningGiven = true;
			}
			return false;
		}

		boolean conceptComponentOutput = false;
		if (c.isDirty()) {
			writeToRF2File(conDeltaFilename, c.toRF2());
			c.setClean();
			conceptComponentOutput = true;
		} else if (!checkAllComponents) {
			return conceptComponentOutput;
		}
		
		for (Description d : c.getDescriptions(ActiveState.BOTH)) {
			conceptComponentOutput |= outputRF2(d);  //Will output langrefset, inactivation indicators and associations in turn
		}
		
		for (AlternateIdentifier a : c.getAlternateIdentifiers()) {
			if (a.isDirty()) {
				writeToRF2File(altIdDeltaFilename, a.toRF2());
				a.setClean();
				conceptComponentOutput = true;
			}
		}

		//Do we have Stated Relationships that need to be converted to axioms?
		//We'll try merging those with any existing axioms.
		if (hasDirtyStatedRelationships(c)) {
			//In the case of eg reasserting an inactive axiom, we don't want to merge axioms
			convertStatedRelationshipsToAxioms(c, true);
			for (AxiomEntry a : AxiomUtils.convertClassAxiomsToAxiomEntries(c)) {
				String axiomModuleId = targetModuleId == null ? c.getModuleId() : targetModuleId;
				a.setModuleId(axiomModuleId);
				a.setEffectiveTime(null);
				c.getAxiomEntries().add(a);
				if (!c.getModuleId().equals(axiomModuleId)) {
					LOGGER.warn("Mismatch between Concept and Axiom module: {} vs {}", c, a);
				}
				conceptComponentOutput = true;
				//We've created a new axiomEntry, so ensure it's registered with the GL
				gl.populateComponentMapForConcept(c);
			}
			
			//Now output inferred relationships
			for (Relationship r : c.getRelationships(CharacteristicType.INFERRED_RELATIONSHIP, ActiveState.BOTH)) {
				conceptComponentOutput |= outputRF2(r);
			}
		} else {
			for (Relationship r : c.getRelationships()) {
				//Don't output relationships that are part of an axiom
				if (!r.fromAxiom()) {
					conceptComponentOutput |= outputRF2(r);
				}
			}
		}
		
		for (InactivationIndicatorEntry i: c.getInactivationIndicatorEntries()) {
			conceptComponentOutput |= outputRF2(i);
		}
		
		for (AssociationEntry h: c.getAssociationEntries()) {
			conceptComponentOutput |= outputRF2(h);
		}
		
		for (AxiomEntry a: c.getAxiomEntries()) {
			conceptComponentOutput |= outputRF2(a);
		}

		conceptComponentOutput |= outputComponentAnnotations(c);

		for (RefsetMember rm : c.getOtherRefsetMembers()) {
			conceptComponentOutput |= outputRF2(rm);
		}
		return conceptComponentOutput;
	}

	protected boolean outputRF2(RefsetMember rm) throws TermServerScriptException {
		boolean componentWasDirty = rm.isDirty();
		if (rm.isDirty() && !dryRun) {
			if (!canOutputRF2(rm)) {
				throw new TermServerScriptException("No delta file available for refset member " + rm);
			}
			//What sort of refset member is this?
			int additionalFieldCount = rm.getAdditionalFields().size();
			String fileToWriteTo = simpleRefsetDeltaFilename;
			if (rm.getComponentType() == ComponentType.REFSET_DESCRIPTOR) {
				fileToWriteTo = refsetDescriptorDeltaFilename;
			} else if (additionalFieldCount == 1) {
				fileToWriteTo = simpleMapDeltaFilename;
			}
			writeToRF2File(fileToWriteTo, rm.toRF2());
			rm.setClean();
		}
		return componentWasDirty;
	}

	protected boolean canOutputRF2(RefsetMember rm) {
		return rm.getAdditionalFields().size() <= 1
				|| rm.getComponentType() == ComponentType.REFSET_DESCRIPTOR;
	}

	private boolean hasDirtyStatedRelationships(Concept c) {
		for (Relationship r : c.getRelationships(CharacteristicType.STATED_RELATIONSHIP, ActiveState.BOTH)) {
			if (r.isDirty()) {
				return true;
			}
		}
		return false;
	}

	protected boolean outputRF2(Concept c) throws TermServerScriptException {
		//By default, check for modified descriptions and relationships 
		//even if the concept has not been modified.
		if (!dryRun) {
			return outputRF2(c, true);
		}
		return true;
	}
	

	@Override
	protected List<Component> loadLine(String[] lineItems)
			throws TermServerScriptException {
		if (lineItems[0].contentEquals(BatchEndMarker.NEW_TASK)) {
			batchDelimitersDetected = true;
			return Collections.singletonList(new BatchEndMarker());
		}
		
		//Default implementation is to take the first column and try that as an SCTID
		//Override for more complex implementation.

		//Does this concept exist in memory?  If not (eg for promotions), we might give it
		//an FSN if there's a second column
		Concept c = gl.getConcept(lineItems[0], false, false);
		if (c == null) {
			if (lineItems.length > 1) {
				c = new Concept(lineItems[0], lineItems[1]);
			} else {
				c = gl.getConcept(lineItems[0]);
			}
		}
		return Collections.singletonList(c);
	}

	protected int createOutputArchive() throws TermServerScriptException {
		//Make sure our output is up to date before we start creating the archive
		flushFilesWithWait(false);
		return createOutputArchive(true);
	}

	protected int createOutputArchive(boolean outputModifiedComponents) throws TermServerScriptException {
		return createOutputArchive(outputModifiedComponents, 0);
	}

	protected int createOutputArchive(boolean outputModifiedComponents, int conceptsOutput) throws TermServerScriptException {
		archivesCreated++;
		if (dryRun) {
			String msg = "Dry run, skipping archive No. " + archivesCreated + " creation";
			LOGGER.info(msg);
			report((Concept) null, Severity.NONE, ReportActionType.INFO, msg);
		} else {
			if (outputModifiedComponents) {
				conceptsOutput += outputModifiedComponents(true);
			}
			getRF2Manager().flushFiles(true); //Just flush the RF2, we might want to keep the report going
			lastArchiveCreated = SnomedUtils.createArchive(new File(outputDirName));
			String msg = "Created " + lastArchiveCreated.getName() + " containing " + conceptsOutput + " concepts";
			LOGGER.info(msg);
			report((Concept) null, Severity.NONE, ReportActionType.INFO, msg);
			if (this instanceof DeltaGeneratorWithAutoImport thisAutoImport) {
				thisAutoImport.addArchiveCreated(lastArchiveCreated);
			}
			return conceptsOutput;
		}
		return 0;
	}

	@Override
	protected boolean inScope(Component c, boolean includeExpectedExtensionModules) {
		if (project.getKey().endsWith(ZIP_EXTENSION)) {
				//If we're working from a zip file, then we're targeting whatever module we said as part of this Delta generation
				return sourceModuleIds.contains(c.getModuleId());
		}
		return super.inScope(c, includeExpectedExtensionModules);
	}

	protected void process() throws TermServerScriptException {
		throw new UnsupportedOperationException("Override process() in your DeltaGenerator");
	}

	protected void standardExecutionWithIds(String[] args) throws TermServerScriptException {
		standardExecution(args, true);
	}

	protected void standardExecution(String[] args) throws TermServerScriptException {
		standardExecution(args, false);
	}

	protected void standardExecution(String[] args, boolean newIdsRequired) throws TermServerScriptException{
		try {
			runStandAlone = false;
			this.newIdsRequired = newIdsRequired;
			init(args);
			loadProjectSnapshot();
			postInit(GFOLDER_ADHOC_UPDATES);
			process();
			flushFiles(false);
			if (!dryRun) {
				createOutputArchive(true, conceptsInLastBatch);
			}
			if (this instanceof DeltaGeneratorWithAutoImport thisAutoImport) {
				thisAutoImport.importArchiveToTask(lastArchiveCreated);
			}
		} finally {
			finish();
		}
	}

	public File getLastArchiveCreated () {
		return lastArchiveCreated;
	}
	
	protected void close(ZipInputStream zis) {
		try {
			zis.closeEntry();
			zis.close();
		} catch (Exception e) {
			//Well, we tried.
		} 
	}
}