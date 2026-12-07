package org.ihtsdo.termserver.scripting.delta;

import java.io.File;
import java.util.*;
import java.util.stream.Collectors;

import org.ihtsdo.otf.rest.client.terminologyserver.pojo.Component;
import org.ihtsdo.otf.utils.SnomedUtilsBase;
import org.ihtsdo.otf.utils.StringUtils;
import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.termserver.scripting.AxiomUtils;
import org.ihtsdo.termserver.scripting.client.TermServerClient;

import org.ihtsdo.termserver.scripting.domain.*;
import org.ihtsdo.termserver.scripting.snapshot.ArchiveImporter;
import org.ihtsdo.termserver.scripting.snapshot.SnapshotConfiguration;
import org.ihtsdo.termserver.scripting.util.SecondaryAxiomHelper;
import org.ihtsdo.termserver.scripting.util.SnomedUtils;
import org.snomed.FileType;
import org.snomed.otf.owltoolkit.conversion.AxiomRelationshipConversionService;
import org.snomed.otf.owltoolkit.conversion.ConversionException;
import org.snomed.otf.owltoolkit.domain.AxiomRepresentation;
import org.snomed.otf.script.dao.ReportSheetManager;

import com.google.common.collect.Sets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Class form a delta of specified concepts from some edition and 
 * promote those (along with attribute values and necessary ancestors)
 * into the core module.
 * TODO Load in the MRCM and properly populate the Never Group attributes
 */
public class ExtractExtensionComponents extends DeltaGeneratorWithAutoImport {

	private static final Logger LOGGER = LoggerFactory.getLogger(ExtractExtensionComponents.class);
	private static final Integer CONCEPTS_PER_ARCHIVE = Integer.MAX_VALUE;
	private static final boolean AUTO_IMPORT = true;
	private static final boolean INTRA_MODULE_EXTRACTION = false; //DO NOT CHECK IN AS TRUE
	private static final boolean EXCLUDE_NON_ENGLISH_TERMS = true;
	private static final boolean CONTAINS_REPLACEMENT_FSNS = false;  //If true, extra column needed in input file!
	private static final boolean INCLUDE_DEPENDENCIES = true;
	private static final boolean INCLUDE_INFERRED_PARENTS = false;  //DO NOT CHECK IN AS TRUE - NEEDED ONLY FOR DRUGS
	private static final boolean COPY_INFERRED_PARENT_RELS_TO_STATED = false;
	private static final boolean MERGE_SECONDARY_AXIOMS = false;  //Merge an extension's secondary axiom into the axiom already on the target server
	protected boolean selectViaReview = false; //If true, then we will only process concepts that have been selected in the review panel
	private static final List<String> KNOWN_DEFECTIVE_PROJECTS = List.of("GEN");
	private static final String SECONDARY_CHECK_PATH = "MAIN";
	private static final String UNEXPECTED_DEPENDENCIES = "Unexpected dependencies included";

	private final Set<Component> allModifiedConcepts = new HashSet<>();
	private final List<Component> noMoveRequired = new ArrayList<>();
	protected final Map<Component, List<String>> conceptOriginTask = new HashMap<>(); //Populated by subclasses selecting concepts via review, so we can report which task(s) a concept came from

	private final Map<String, Concept> loadedConcepts = new HashMap<>();
	TermServerClient secondaryConnection;
	private final AxiomRelationshipConversionService axiomService = new AxiomRelationshipConversionService(NEVER_GROUPED_ATTRIBUTES);
	private final SecondaryAxiomHelper secondaryAxiomHelper = new SecondaryAxiomHelper(this, axiomService);
	
	Queue<List<Component>> archiveBatches = null;
	private boolean ensureConceptsHaveBeenReleased = false;

	Map<String, String> replacementFSNs = new HashMap<>();
	Map<Concept, Concept> knownReplacements = new HashMap<>();
	Set<String> knownMapToCoreLangRefsets = Sets.newHashSet("999001261000000100"); //|National Health Service realm language reference set (clinical part)|

	protected boolean copyInferredRelationshipsToStatedWhereMissing = true;
	protected boolean butNotLaterality = true;
	protected List<Concept> attributeTypesExcludedFromInferredToStated = new ArrayList<>();
	protected Rf2ConceptCreator conceptCreator;
	protected Concept forceNewParent = null; // or MEDICINAL_PRODUCT for UK MPs

	protected List<String> componentIdsToProcess = null; //If it's just a couple, no need for a file, just specify here.
	protected String componentsToProcessEcl = null; // (<<64572001 |Disease|:116676008 |Associated morphology|=46360000 |Abnormal curvature|) {{ C moduleId = 890108001 }}

	protected ReportActionType defaultAction = INTRA_MODULE_EXTRACTION ? ReportActionType.COMPONENT_UPDATED : ReportActionType.MODULE_CHANGE_MADE;

	public static void main(String[] args) throws TermServerScriptException {
		new ExtractExtensionComponents().doComponentExtraction(args);
	}

	@Override
	public void determineNamespaceFromModules() {
		//Normally we'd use the namespace from whatever project/file we're working in, but ExtractExtensionComponents
		//is most often used to perform a promotion, so let's default to "0"
		nameSpace = "0";
	}

	protected void doComponentExtraction(String[] args) throws TermServerScriptException {
		try {
			ReportSheetManager.setTargetFolderId("12ZyVGxnFVXZfsKIHxr3Ft2Z95Kdb7wPl"); //Extract and Promote
			taskPrefix = "";
			runStandAlone = false;
			//No need to specify a module if reading from Snowstorm, we'll pick up the moduleId(s) from the branch metadata
			//sourceModuleIds = SCTID_CORE_MODULE; //NEBCSR are using core module these days.
			//sourceModuleIds = "911754081000004104"; //Nebraska Lexicon Pathology Synoptic module
			//sourceModuleIds = "332351000009108"; //Vet Extension
			init(args);
			ArchiveImporter.setSkipSave(true);

			conceptCreator = Rf2ConceptCreator.build(this);

			if (getProject().getKey().contains("uk_sct2")) {
				LOGGER.warn("UK Edition detected, will not check for OWL axiom / stated relationships");
				getSnapshotConfiguration().setRunIntegrityChecks(false);
				sourceModuleIds = Set.of("999000011000001104", "83821000000107", "999000011000000103", "999000041000000102");
				getSnapshotConfiguration().setExpectStatedParents(false); //UK Edition doesn't do stated modeling
			} else if (getProject().getKey().contains("Argentina")) {
				LOGGER.warn("Argentinian Edition detected");
				sourceModuleIds = Set.of("11000221109");
				getSnapshotConfiguration().setRunIntegrityChecks(false);
			} else if (getProject().getKey().contains("Canadian")) {
				LOGGER.warn("Canadian Edition detected");
				sourceModuleIds = Set.of("20621000087109");
			} else if (getProject().getKey().contains("Uruguay")) {
				LOGGER.warn("Uruguayan Edition detected");
				sourceModuleIds = Set.of("5631000179106");
				getSnapshotConfiguration().setRunIntegrityChecks(false);
			} else if (getProject().getKey().contains("Spanish")) {
				LOGGER.warn("Spanish Edition detected");
				sourceModuleIds = Set.of("450829007");
			} else if (getProject().getKey().contains("Española") || getProject().getKey().contains("SpainExtension")) {
				LOGGER.warn("Spain Edition detected");
				getSnapshotConfiguration().setRunIntegrityChecks(false);
				//Something we could do for Spain is define a levels of strictness for integrity checks,
				//and allow phantom concepts when they're only referenced by inactive components
				sourceModuleIds = Set.of("900000001000122104");
			} else if (getProject().getKey().contains("SpainDrugExtension")) {
				LOGGER.warn("Spain Drug Extension detected");
				getSnapshotConfiguration().setRunIntegrityChecks(false);
				//Something we could do for Spain is define a levels of strictness for integrity checks,
				//and allow phantom concepts when they're only referenced by inactive components
				sourceModuleIds = Set.of("90000011000140108");
			} else if (KNOWN_DEFECTIVE_PROJECTS.contains(getProject().getKey())) {
				getSnapshotConfiguration().setRunIntegrityChecks(false);
			}

			getGraphLoader().setAllowIllegalSCTIDs(true);
			//Recover the current project state from TS (or local cached archive) to allow quick searching of all concepts
			loadProjectSnapshot();  //Not just FSN, load all terms with lang refset also
			//We won't include the project export in our timings
			additionalReportColumns = "Defn Status, Stated Parent(s), Additional Detail, , ";
			postInit(GFOLDER_EXTRACT_AND_PROMOTE);
			startTimer();
			List<Component> conceptsToProcess = determineConceptsToExtract();
			preProcessConcepts(conceptsToProcess, false);
			processFile();
			reportSummaryCounts(SECONDARY_REPORT);
			if (archiveBatches == null) {
				createOutputArchive();
			}
			if (AUTO_IMPORT) {
				importArchiveToTask(getLastArchiveCreated());
			}
		} finally {
			finish();
		}
	}

	// Use this method for loading standalone edition (no dependencies) archives that are present locally in the /releases folder.
	// For other scenarios replace it with the superclass' method that makes use of the Module Storage Coordinator.
	@Override
	protected void loadProjectSnapshot() throws TermServerScriptException {
		SnapshotConfiguration config = getSnapshotConfiguration();

		if (project.getKey().endsWith(".zip")) {
			config.setSource(this.project.getKey());
			File archive = new File("releases/" + config.getSource());
			if (!archive.canRead()) {
				throw new TermServerScriptException("Unable to read " + archive);
			}
			ArchiveImporter archiveImporter = new ArchiveImporter(gl, config);
			archiveImporter.loadArchive(archive, FileType.SNAPSHOT, true);

			this.setReportName((String)null);
		} else {
			super.loadProjectSnapshot(); //Default behaviour if we're working with projects
		}
	}

	@Override
	protected String getProposedTargetModuleId() {
		//Usually extracting for promotion into the International Edition
		return SCTID_CORE_MODULE;
	}

	@Override
	protected void init (String[] args) throws TermServerScriptException {
		super.init(args);
		println("Select an environment for live secondary checking.");
		for (int i=0; i < getEnvironments().length; i++) {
			println("  " + i + ": " + getEnvironments()[i]);
		}
		int envChoice = Integer.parseInt(ui.askWithDefault("Choice", String.valueOf(envIndex)));
		String secondaryURL = getEnvironments()[envChoice];

		if (!secondaryURL.equals(url)) {
			String secondaryCookie = ui.askWithDefault("Please enter your authenticated cookie for connection to " + secondaryURL, "");
			secondaryConnection = createTSClient(secondaryURL, secondaryCookie);
		} else {
			println("Existing authentication cookie will be used for secondary connection");
			secondaryConnection = createTSClient(url, authenticatedCookie);
		}
	}

	@Override
	public void postInit(String googleFolder) throws TermServerScriptException {
		knownReplacements.put(gl.getConcept("261231004|Local flap|"), gl.getConcept("256683004|Flap|"));
		knownReplacements.put(gl.getConcept("367651003 |Malignant neoplasm of p, s, or u origin|"), gl.getConcept("1240414004 |Malignant neoplasm|"));
		initialiseSummaryInformation(UNEXPECTED_DEPENDENCIES);

		if (butNotLaterality) {
			attributeTypesExcludedFromInferredToStated = List.of(gl.getConcept("272741003 |Laterality (attribute)|"));
		}

		String[] columnHeadings = new String[]{
				"SCTID, FSN, SemTag, Severity, Action, Details," + additionalReportColumns,
				"Category, Item, Count"
		};

		String[] tabNames = new String[]{
				"Delta Records Created",
				"Summary"
		};

		postInit(googleFolder, tabNames, columnHeadings);
	}
	
	private List<Component> determineConceptsToExtract() throws TermServerScriptException {
		//Are we working with ecl, a hard coded list, or pulling from a file?
		List<Component> conceptsToProcess;
		if (componentsToProcessEcl != null) {
			conceptsToProcess = findConcepts(componentsToProcessEcl).stream()
					.map(c -> (Component)c)
					.collect(Collectors.toList()); //Not 'toList' here because we need a mutable collection
		} else if (componentIdsToProcess != null && !componentIdsToProcess.isEmpty()) {
			conceptsToProcess = componentIdsToProcess.stream()
					.map(s -> (Component)gl.getConceptSafely(s))
					.collect(Collectors.toList());  //Not 'toList' here because we need a mutable collection
		} else if (getInputFile(0) == null && selectViaReview) {
			conceptsToProcess = getConceptsInReview();
		} else {
			conceptsToProcess = super.processFile();
		}
		return conceptsToProcess;
	}

	protected void preProcessConcepts(List<Component> componentsOfInterest, boolean viaReview) throws TermServerScriptException {
		archiveBatches = new ArrayDeque<>();
		Set<Component> excludeComponents = identifyComponentsToExclude(componentsOfInterest, viaReview);
		componentsOfInterest.removeAll(excludeComponents);
		assignToArchiveBatches(componentsOfInterest);
	}

	private Set<Component> identifyComponentsToExclude(List<Component> componentsOfInterest, boolean viaReview) throws TermServerScriptException {
		Set<Component> excludeComponents = new HashSet<>();
		Set<Component> componentsSeen = new HashSet<>();
		for (Component c : componentsOfInterest) {
			if (!componentsSeen.add(c)) {
				LOGGER.warn("Duplicate concept identified for transfer: {}", c);
				continue;
			}

			if (c.getModuleId() == null) {
				reportMissingConcept(c, viaReview);
				excludeComponents.add(c);
			}

			if (ensureConceptsHaveBeenReleased && !c.isReleased()) {
				throw new IllegalStateException(c + " has not been released");
			}
		}
		return excludeComponents;
	}

	private void reportMissingConcept(Component c, boolean viaReview) throws TermServerScriptException {
		String msg = viaReview ? "Concept appearing in review has been deleted?" : "Concept not found in target location";
		List<String> originTasks = conceptOriginTask.get(c);
		if (originTasks != null && !originTasks.isEmpty()) {
			msg += " (originally from task " + String.join(", ", originTasks) + ")";
		}
		report((Concept)c, Severity.HIGH, ReportActionType.VALIDATION_CHECK, msg);
	}

	private void assignToArchiveBatches(List<Component> componentsOfInterest) throws TermServerScriptException {
		//If we can fit everything we're loading into a single batch file, then we don't need
		//to worry about what concepts go in what Zip file.
		if (batchDelimitersDetected) {
			assignConceptsToBatchesUsingDelimiter(componentsOfInterest);
		} else if (componentsOfInterest.size() < CONCEPTS_PER_ARCHIVE) {
			archiveBatches.add(componentsOfInterest);
		} else {
			assignConceptsToBatches(componentsOfInterest);
		}
	}

	private void assignConceptsToBatchesUsingDelimiter(List<Component> componentsOfInterest) {
		List<Component> thisBatch = new ArrayList<>();
		for (Component c : componentsOfInterest) {
			if (c instanceof BatchEndMarker) {
				archiveBatches.add(thisBatch);
				thisBatch = new ArrayList<>();
			} else {
				thisBatch.add(c);
			}
		}
		
		if (!thisBatch.isEmpty()) {
			archiveBatches.add(thisBatch);
		}
	}

	private void assignConceptsToBatches(List<Component> componentsOfInterest) throws TermServerScriptException {
		//Work through these and group parents with children.
		//However, if a parent has more children than we have concepts in a task,
		//then we have a problem.
		Map<Concept, Set<Concept>> parentChildMap = new HashMap<>();
		Set<Concept> allocatedConcepts = new HashSet<>();
		
		//Concepts that have no ancestors to group in with can be placed in any set
		Queue<Concept> footlooseConcepts = new ArrayDeque<>();

		for (Component component : componentsOfInterest) {
			Concept c = (Concept)component;
			assignConceptToBatch(c, componentsOfInterest, parentChildMap, allocatedConcepts, footlooseConcepts);
		}
		
		//Now work through the list and see if we can fit any together
		Set<Concept> batchesAvailableToMerge = new HashSet<>(parentChildMap.keySet());
		mergeBatches(parentChildMap, batchesAvailableToMerge);
		
		//Now allocate the footloose concepts to fill up existing or new batches
		allocateFootLooseConcepts(parentChildMap, componentsOfInterest, footlooseConcepts);
		
		//Add these batches into our queue, as we log the size of each one
		LOGGER.info("Batches Formed:");
		int batchNo = 0;
		for (Concept batchParent : new HashSet<>(parentChildMap.keySet())) {
			++batchNo;
			List<Component> thisBatch = new ArrayList<>();
			thisBatch.add(batchParent);
			thisBatch.addAll(parentChildMap.get(batchParent));
			LOGGER.info("{}: {} - {}", batchNo, batchParent, thisBatch.size());
			archiveBatches.add(thisBatch);
		}
		
		//Any concepts left footloose can now be added into additional batches
		List<Component> thisBatch = new ArrayList<>();
		while (!footlooseConcepts.isEmpty()) {
			thisBatch.add(footlooseConcepts.remove());
			if (thisBatch.size() == CONCEPTS_PER_ARCHIVE) {
				archiveBatches.add(thisBatch);
				batchNo++;
				LOGGER.info("{}: No Hierarchy - {}", batchNo, thisBatch.size());
				thisBatch = new ArrayList<>();
			}
		}
		
		if (!thisBatch.isEmpty()) {
			archiveBatches.add(thisBatch);
			batchNo++;
			LOGGER.info("{}: No Hierarchy - {}", batchNo, thisBatch.size());
		}
		
		long totalConceptsInBatches = archiveBatches.stream()
				.mapToLong(Collection::size)
				.sum();
		LOGGER.info("Total concepts pre-processed into batches: {}", totalConceptsInBatches);
		
		if ((int)totalConceptsInBatches != componentsOfInterest.size()) {
			throw new TermServerScriptException("Expected to allocated " + componentsOfInterest.size() + " concepts.");
		}
		
	}

	private void allocateFootLooseConcepts(Map<Concept, Set<Concept>> parentChildMap, List<Component> componentsOfInterest, Queue<Concept> footlooseConcepts) throws TermServerScriptException {
		LOGGER.info("Allocating " + footlooseConcepts.size() + " loose concepts to " + parentChildMap.size() + " existing batches");
		for (Concept batchParent : new HashSet<>(parentChildMap.keySet())) {
			int thisBatchSize = parentChildMap.get(batchParent).size() + 1;
			if (thisBatchSize >= CONCEPTS_PER_ARCHIVE) {
				continue;
			}
			do {
				Concept topUp = footlooseConcepts.remove();
				parentChildMap.get(batchParent).add(topUp);
				thisBatchSize = parentChildMap.get(batchParent).size() + 1;
			} while (thisBatchSize < CONCEPTS_PER_ARCHIVE && !footlooseConcepts.isEmpty());
		}

		//The number of concepts in the map plus the footloose concepts should add up to our total
		long mapCount = parentChildMap.values().stream()
				.mapToLong(Collection::size)
				.sum();
		mapCount += parentChildMap.size();  //Also add 1 for each parent
		if (((int)mapCount + footlooseConcepts.size()) != componentsOfInterest.size()) {
			//Which concepts have gone missing?
			Set<Concept> allocated = parentChildMap.values().stream()
					.flatMap(Collection::stream)
					.collect(Collectors.toSet());
			allocated.addAll(parentChildMap.keySet());
			allocated.addAll(footlooseConcepts);
			componentsOfInterest.removeAll(allocated);
			componentsOfInterest.forEach(c -> LOGGER.error("Gone missing: {}", c));
			throw new TermServerScriptException("Batched count " + mapCount + " + " +  footlooseConcepts.size() + " does not equal expected " + componentsOfInterest.size() + " concepts.");
		}
	}

	private void assignConceptToBatch(Concept c, List<Component> componentsOfInterest, Map<Concept, Set<Concept>> parentChildMap, Set<Concept> allocatedConcepts, Queue<Concept> footlooseConcepts) throws TermServerScriptException {
		boolean alsoImportingAncestors = false;
		boolean alsoImportingDescendants = false;

		Set<Concept> ancestorsToImport = gl.getAncestorsCache().getAncestors(c, true);  //Need a mutable set
		//If no ancestors in common with what we're loading, then concept is free
		ancestorsToImport.retainAll(componentsOfInterest);
		if (!ancestorsToImport.isEmpty()) {
			alsoImportingAncestors = true;
			//We'll stop here and allow that ancestor to pick up its descendants when its turn comes
			return;
		}

		//Does this concept have descendants that we want to group with it?
		//We need the parents to be imported before any children, so rework any set as one that maintains the order input
		Set<Concept> descendantsToImport = gl.getDescendantsCache().getDescendants(c, true);
		descendantsToImport.retainAll(componentsOfInterest);
		if (!descendantsToImport.isEmpty()) {
			alsoImportingDescendants = true;
			LOGGER.info("{} has {} descendants to import", c, descendantsToImport.size());
			if (descendantsToImport.size() >= CONCEPTS_PER_ARCHIVE) {
				//We'll need to load this concept in its own import and promote to the project
				//so it's available as a parent for subsequent loads
				int excess = descendantsToImport.size() - CONCEPTS_PER_ARCHIVE;
				LOGGER.warn("Exceeding batch size by {} for {} ({} descendants).  Consider pre-importing and promoting first.", excess, c, descendantsToImport.size());
			}
			//Don't want to import a concept twice, but if we do, we have a problem
			int origSize = descendantsToImport.size();
			descendantsToImport.removeAll(allocatedConcepts);
			if (origSize != descendantsToImport.size()) {
				throw new TermServerScriptException(c + " has descendants already being imported by another concept - investigate");
			}

			allocatedConcepts.addAll(descendantsToImport);
			parentChildMap.put(c, descendantsToImport);
		}

		if (!alsoImportingAncestors && !alsoImportingDescendants) {
			footlooseConcepts.add(c);
		}
	}

	private void mergeBatches(Map<Concept, Set<Concept>> parentChildMap, Set<Concept> batchesAvailableToMerge) {
		for (Concept batchParent : new HashSet<>(parentChildMap.keySet())) {
			//Have we already merged this batch?
			if (!batchesAvailableToMerge.contains(batchParent)) {
				continue;
			}
			batchesAvailableToMerge.remove(batchParent);

			Concept bestMerge = null;
			do {
				//How many concepts are in this batch, +1 for the parent itself
				Set<Concept> batchContents = parentChildMap.get(batchParent);
				int thisBatchSize = batchContents.size() + 1;
				int topUpSize = CONCEPTS_PER_ARCHIVE - thisBatchSize;
				bestMerge = findBestMerge(parentChildMap, batchesAvailableToMerge, topUpSize);
				if (bestMerge != null) {
					batchesAvailableToMerge.remove(bestMerge);
					Set<Concept> thisBatch = parentChildMap.get(batchParent);
					thisBatch.add(bestMerge);
					thisBatch.addAll(parentChildMap.get(bestMerge));
					LOGGER.info("Adding {}({}) to batch with parent {}",bestMerge, (parentChildMap.get(bestMerge).size() + 1), batchParent);
					parentChildMap.remove(bestMerge);
				}
			} while (bestMerge != null);
		}
	}

	private Concept findBestMerge(Map<Concept, Set<Concept>> parentChildMap, Set<Concept> batchesAvailableToMerge,
			int maxTopUpSize) {
		Concept closestToIdealTopUp = null;
		int closestTopUpSize = 0;
		for (Concept thisTopUpBatch : batchesAvailableToMerge) {
			int thisTopUpSize = parentChildMap.get(thisTopUpBatch).size() + 1; //The parent itself getsIncluded
			if (thisTopUpSize > closestTopUpSize && thisTopUpSize <= maxTopUpSize) {
				closestToIdealTopUp = thisTopUpBatch;
				closestTopUpSize = thisTopUpSize;
			}
		}
		return closestToIdealTopUp;
	}

	@Override
	protected List<Component> processFile() throws TermServerScriptException {
  List<Component> allIdentifiedConcepts;
		if (archiveBatches != null) {
			int batchNum = 0;
			while (!archiveBatches.isEmpty()) {
				batchNum++;
				LOGGER.info("Processing archive batch {}", batchNum);
				process(archiveBatches.remove());
				createOutputArchive();
				//Are we doing more?
				if (batchDelimitersDetected || CONCEPTS_PER_ARCHIVE < Integer.MAX_VALUE) {
					//Don't need to set components clean.  We'll do this at point of RF2 Output
					if (!archiveBatches.isEmpty()) {
						outputDirName = "output"; //Reset so we don't end up with _1_1_1
						initialiseOutputDirectory();
						initialiseFileHeaders();
					}
				}
			}
		} else {
			if (StringUtils.isEmpty(eclSubset)) {
				allIdentifiedConcepts = super.processFile();
			} else {
				allIdentifiedConcepts = new ArrayList<>(findConcepts(eclSubset));
			}
			return process(allIdentifiedConcepts);
		}
		return null;
	}

	private List<Component> process(List<Component> componentsToProcess) throws TermServerScriptException {
		incrementSummaryInformation("Concepts specified", componentsToProcess.size());
		LOGGER.info("Extracting specified concepts");
		for (Component thisComponent : componentsToProcess) {
			extractComponent((Concept)thisComponent, componentsToProcess, true);
		}
		return componentsToProcess;
	}

	protected void extractComponent(Concept thisConcept, List<Component> componentsToProcess, boolean doAdditionalProcessing) throws TermServerScriptException {
		//We will not copy inferred relationship to stated if there is no stated modelling, because we'll pick up the whole concept
		//further down.
		if (copyInferredRelationshipsToStatedWhereMissing && hasStatedModeling(thisConcept)) {
			restateInferredRelationships(thisConcept, COPY_INFERRED_PARENT_RELS_TO_STATED, attributeTypesExcludedFromInferredToStated);
		}

		//If we don't have a module id for this identified concept, then it doesn't properly exist in this release
		if (thisConcept.getModuleId() == null) {
			report(thisConcept, Severity.CRITICAL, ReportActionType.VALIDATION_ERROR, "Concept specified for extract not found in input Snapshot");
			return;
		}

		if (!thisConcept.isActiveSafely()) {
			report(thisConcept, Severity.CRITICAL, ReportActionType.VALIDATION_ERROR, "Concept is inactive, skipping");
			return;
		}

		//Have we already processed this concept because it was a dependency of another concept?
		if (allModifiedConcepts.contains(thisConcept)) {
			report(thisConcept, Severity.LOW, ReportActionType.INFO, "Concept specified for transfer but already processed as a dependency (or is duplicate).");
			return;
		}
		try {
			if (!switchModule(thisConcept, componentsToProcess)) {
				addSummaryInformation("Specified but no movement", thisConcept);
				incrementSummaryInformation("Concepts no movement required");
			} else if (thisConcept.getDefinitionStatus().equals(DefinitionStatus.FULLY_DEFINED) &&
					SnomedUtils.countAttributes(thisConcept, CharacteristicType.STATED_RELATIONSHIP) == 0) {
				//Check we're not ending up with a Sufficiently Defined concept with only ISAs
				report(thisConcept, Severity.HIGH, ReportActionType.VALIDATION_CHECK, "Concept SD with only ISAs ", thisConcept.toExpression(CharacteristicType.STATED_RELATIONSHIP));
			}
			if (doAdditionalProcessing) {
				doAdditionalProcessing(thisConcept, componentsToProcess);
			}
		} catch (IllegalStateException e) {
			throw new TermServerScriptException("Exception while processing: " + thisConcept, e);
		} catch (TermServerScriptException e) {
			report(thisConcept, Severity.CRITICAL, ReportActionType.API_ERROR, "Exception while processing: " + e.getMessage() + " : " + SnomedUtils.getStackTrace(e));
		}
	}

	protected void doAdditionalProcessing(Concept c, List<Component> componentsToProcess) throws TermServerScriptException {
		//Override this method in subclasses to do additional processing
	}

	private boolean switchModule(Concept c, List<Component> componentsToProcess) throws TermServerScriptException {
		boolean conceptAlreadyTransferred = false;

		//Have we already attempted to move this concept?  Don't try again
		if (noMoveRequired.contains(c)) {
			return false;
		}
		
		if (c.getModuleId() ==  null) {
			report(c, Severity.HIGH, ReportActionType.VALIDATION_ERROR, "Concept does not specify a module!  Unable to switch.");
			return false;
		}
		//It's possible that this concept has already been transferred by an earlier run if it was identified as a dependency, so 
		//we have to check every concept.
		Concept conceptOnTS = loadConcept(c);
		
		//Switch the module of this concept, then all active descriptions and relationships
		//As long as the current module is not equal to the target module, we'll switch it
		//And even then we might do it, if it's missing from the target server (eg NEBCSR)
		if (conceptOnTS.equals(NULL_CONCEPT)) {
			switchModuleOfConceptNotOnTS(c, componentsToProcess);
		} else {
			conceptAlreadyTransferred = true;
			if (switchModuleOfConceptAlreadyOnTS(c, componentsToProcess, conceptOnTS)) {
				return false;
			}
		}
		
		boolean subComponentsMoved = switchModuleOfSubComponents(c, componentsToProcess, conceptOnTS);
		
		if (conceptAlreadyTransferred && !subComponentsMoved) {
			return false;
		}
		
		allModifiedConcepts.add(c);
		c.setModified(); //Specify a change in the concept somewhere so that when we come to output RF2
		//We're not checking every component in the whole Ontology, just asking initially at the concept level

		//Register this concept again with the GL so that whatever we've done, the components are known such that they can be cleaned
		gl.populateComponentMapForConcept(c);
		
		if (conceptAlreadyTransferred) {
			incrementSummaryInformation("Existing concept, additional components moved");
		}
		
		return true;
	}

	private boolean switchModuleOfSubComponents(Concept c, List<Component> componentsToProcess, Concept conceptOnTS) throws TermServerScriptException {
		boolean subComponentsMoved = false;
		if (CONTAINS_REPLACEMENT_FSNS) {
			replaceFsnInTransit(c);
			subComponentsMoved = true;
		} else {
			subComponentsMoved = moveDescriptions(c, conceptOnTS);
		}

		subComponentsMoved |= switchModuleOfRelationships(c, conceptOnTS, componentsToProcess);

		//Policy is not to moved inferred modelling
		//Unless we also want the inferred parents
		if (INCLUDE_INFERRED_PARENTS) {
			for (Relationship r : c.getRelationships(CharacteristicType.INFERRED_RELATIONSHIP, IS_A, ActiveState.ACTIVE)) {
				if ((!r.getModuleId().equals(targetModuleId) && !r.getModuleId().equals(SCTID_MODEL_MODULE))) {
					moveRelationshipTarget(r, componentsToProcess);
					subComponentsMoved = true;
				}
			}
		}

		for (AxiomEntry a : c.getAxiomEntries(ActiveState.ACTIVE, true)) {
			//We have an issue with concepts in the examined space already
			//having the target module but needing to move anyway.  So
			//attempt the move and see what we're missing.
			if (moveAxiomToTargetModule(c, a, conceptOnTS, componentsToProcess)) {
				subComponentsMoved = true;
			}
		}

		if (MERGE_SECONDARY_AXIOMS && !conceptOnTS.equals(NULL_CONCEPT)) {
			subComponentsMoved |= secondaryAxiomHelper.mergeSecondaryAxioms(c, conceptOnTS);
		}
		return subComponentsMoved;
	}

	private boolean switchModuleOfRelationships(Concept c, Concept conceptOnTS, List<Component> componentsToProcess) throws TermServerScriptException {
		boolean subComponentsMoved = false;
		boolean relationshipMoved = false;
		boolean relationshipAlreadyMoved = false;
		for (Relationship r : c.getRelationships(CharacteristicType.STATED_RELATIONSHIP, ActiveState.ACTIVE)) {
			//If this is an axiom-based relationship, then we'll catch that below with an axiom move
			//Actually, if any of them are axiom based, then we don't need to check the others.
			if (r.fromAxiom()) {
				break;
			}

			//Rel may already be in the target module, but be missing from the target server
			if (!conceptOnTS.getRelationships(r).isEmpty()) {
				relationshipAlreadyMoved = true;
			} else {
				if (r.isActiveSafely() && !r.fromAxiom()) {
					LOGGER.info("Unexpected active stated relationship not from axiom: {}", r);
				}
				if (moveRelationshipToTargetModule(r, conceptOnTS, componentsToProcess)) {
					subComponentsMoved = true;
					relationshipMoved = true;
				}
			}
		}

		//Did we move some of the modeling but not all of it?  Warn about that if so
		if (relationshipMoved && relationshipAlreadyMoved) {
			report(c, Severity.HIGH, ReportActionType.VALIDATION_CHECK, "Partial move on the modeling.  Exported axiom may be incomplete.");
		}
		return subComponentsMoved;
	}

	/**
	 * @return true if we've been asked to switch a concept that IS aleady on the target server, but wasn't in our original list of concepts to transfer
	 * @throws TermServerScriptException
	 */
	private boolean switchModuleOfConceptAlreadyOnTS(Concept c, List<Component> componentsToProcess, Concept conceptOnTS) throws TermServerScriptException {
		//Changing the moduleId won't mark concept dirty unless it really does change
		//Don't move any concepts already in the model module
		if (!componentsToProcess.contains(c)) {
			//If this _isn't_ a concept that was originally listed for transfer, and it does exist on the target server,
			//then we won't look any closer at it.
			return true;
		}
		if (INTRA_MODULE_EXTRACTION || !c.getModuleId().equals(SCTID_MODEL_MODULE)) {
			c.setModuleId(targetModuleId);
			if (c.getModuleId().equals(targetModuleId) && !INTRA_MODULE_EXTRACTION) {
				report(c, Severity.HIGH, ReportActionType.NO_CHANGE, "Specified concept already in target module: " + c.getModuleId() + " checking for additional modeling in source module.");
			} else {
				String expectationModified = INTRA_MODULE_EXTRACTION ? "" : "Odd situation. ";
				String furtherDetail = INTRA_MODULE_EXTRACTION ? "." : " in module " + conceptOnTS.getModuleId() + " and also in local content in module " + c.getModuleId() + ".";
				String msg = expectationModified + "Concept already exists at destination" + furtherDetail;
				LOGGER.warn(msg);
				report(c, Severity.HIGH, ReportActionType.INFO, msg + " Looking for additional modelling anyway.");
			}
		}
		return false;
	}

	private void switchModuleOfConceptNotOnTS(Concept c, List<Component> componentsToProcess) throws TermServerScriptException {
		//NEBCSR is a bit loose with its modules.  Allow CORE to be used without complaining
		if (!sourceModuleIds.contains(c.getModuleId()) && !c.getModuleId().equals(SCTID_CORE_MODULE)) {
			report(c, Severity.MEDIUM, ReportActionType.VALIDATION_CHECK, "Specified concept in unexpected module, switching anyway", c.getModuleId());
		}
		//Was this concept originally specified, or picked up as a dependency?
		String parents = parentsToString(c);

		if (componentsToProcess.contains(c)) {
			report(c, Severity.LOW, defaultAction, "Specified concept, module set to " + targetModuleId, c.getDefinitionStatus().toString(), parents);
		} else {
			report(c, Severity.MEDIUM, ReportActionType.CONCEPT_CHANGE_MADE, "Dependency concept, module set to " + targetModuleId, c.getDefinitionStatus().toString(), parents);
		}
		c.setModuleId(targetModuleId);
		//mark it as dirty explicitly, just in case it already had this module!
		c.setDirty();
		incrementSummaryInformation("Concepts moved");

		allModifiedConcepts.add(c);

		//If we have no stated modelling (either stated relationships or those extracted from an axiom),
		//create an Axiom Entry from the inferred rels.
		if (!hasStatedModeling(c)) {
			if (forceNewParent != null) {
				forceReplacementOfParent(c);
			}
			convertInferredRelsToAxiomEntry(c);
		}
	}

	private void forceReplacementOfParent(Concept c) throws TermServerScriptException {
		c.getRelationships().removeIf(r ->
				r.getCharacteristicType() == CharacteristicType.INFERRED_RELATIONSHIP &&
						r.getType() == IS_A &&
						r.isActiveSafely()
		);
		Relationship parentRel = new Relationship(IS_A, forceNewParent);
		parentRel.setCharacteristicType(CharacteristicType.INFERRED_RELATIONSHIP);
		parentRel.setModuleId(targetModuleId);
		parentRel.setId(getRelIdGenerator().getSCTID());
		c.addRelationship(parentRel);
	}

	private boolean hasStatedModeling(Concept c) {
		return !c.getRelationships(CharacteristicType.STATED_RELATIONSHIP, ActiveState.ACTIVE).isEmpty();
	}

	private void replaceFsnInTransit(Concept c) throws TermServerScriptException {
		List<Description> replacementTerms = new ArrayList<>();
		String fsnTern = replacementFSNs.get(c.getId());
		if (StringUtils.isEmpty(fsnTern)) {
			throw new IllegalStateException("No replacement FSN provided for " + c.getId() + " - please check your replacementFSNs map");
		}
		Description fsn = Description.withDefaults(fsnTern, DescriptionType.FSN, Acceptability.PREFERRED);
		conceptCreator.populateComponentId(c, fsn, c.getModuleId());

		replacementTerms.add(fsn);

		String ptTerm = SnomedUtilsBase.deconstructFSN(fsnTern)[0];
		Description pt = Description.withDefaults(ptTerm, DescriptionType.SYNONYM, Acceptability.PREFERRED);
		conceptCreator.populateComponentId(c, pt, c.getModuleId());
		replacementTerms.add(pt);
		c.setDescriptions(replacementTerms);
	}

	protected boolean moveDescriptions(Concept c, Concept conceptOnTS) throws TermServerScriptException {
		boolean subComponentsMoved = false;
		for (Description d : c.getDescriptions(ActiveState.BOTH)) {
			//We're going to skip any non-English Descriptions
			if (EXCLUDE_NON_ENGLISH_TERMS && !d.getLang().equals("en")) {
				continue;
			}
			boolean thisDescMoved = false;
			//Move descriptions if concept doesn't exist in target location, or module id is not target
			//OR if the concept in the target location doesn't know about this description id.
			//OR if the description has been inactivated in the new location
			if (conceptOnTS.equals(NULL_CONCEPT)
					|| (!d.getModuleId().equals(targetModuleId) && !d.getModuleId().equals(SCTID_MODEL_MODULE))
					|| conceptOnTS.getDescription(d.getId()) == null
					|| SnomedUtils.hasLangRefsetDifference(d.getId(), c, conceptOnTS)
					|| SnomedUtils.hasDescActiveStateDifference(d.getId(), c, conceptOnTS)) {
				//However, don't move inactive descriptions if they don't already exist at the target location
				if (!d.isActiveSafely() && conceptOnTS.getDescription(d.getId()) == null) {
					LOGGER.info("Skipping inactive description, not existing in target location: {}", d);
					continue;
				}

				if (moveDescriptionToTargetModule(d, conceptOnTS)) {
					subComponentsMoved = true;
					thisDescMoved = true;
				}
			} else if (conceptOnTS != null && !conceptOnTS.equals(NULL_CONCEPT)){
				//Is this description already in the target module but not held on the target server?
				if (conceptOnTS.getDescription(d.getId()) == null) {
					if (moveDescriptionToTargetModule(d, conceptOnTS)) {
						subComponentsMoved = true;
						thisDescMoved = true;
					}
				}
			}

			if (thisDescMoved && !conceptOnTS.equals(NULL_CONCEPT)) {
				//Do we need to demote existing content to make way for the new?
				if (d.getType().equals(DescriptionType.FSN)) {
					String existingFsnId = conceptOnTS.getFSNDescription().getId();
					Description loadedFSN = c.getDescription(existingFsnId);
					if (loadedFSN != null && !existingFsnId.equals(loadedFSN.getId())) {
						report(c, Severity.MEDIUM, ReportActionType.DESCRIPTION_INACTIVATED, "Existing FSN on TS inactivated to make way for imported content.", loadedFSN);
						setDescriptionAndLangRefModule(loadedFSN);
						loadedFSN.setActive(false, true); //Force dirty flag
						subComponentsMoved = true;
					}
				} else if (d.isPreferred() && d.getType().equals(DescriptionType.SYNONYM)) {
					String existingPtId = conceptOnTS.getPreferredSynonym(US_ENG_LANG_REFSET).getId();
					Description loadedPT = c.getDescription(existingPtId);
					if (loadedPT != null && !existingPtId.equals(loadedPT.getId())) {
						report(c, Severity.MEDIUM, ReportActionType.DESCRIPTION_INACTIVATED, "Existing PT on TS demoted to make way for imported content.", loadedPT);
						setDescriptionAndLangRefModule(loadedPT);
						loadedPT.setActive(true); //Will only mark dirty if not already active
						//Only demote to US acceptable if currently preferred in US
						if (loadedPT.isPreferred(US_ENG_LANG_REFSET)) {
							loadedPT.setAcceptability(US_ENG_LANG_REFSET, Acceptability.ACCEPTABLE);
						}

						//Only demote to GB acceptable if currently preferred in GB
						if (loadedPT.isPreferred(GB_ENG_LANG_REFSET)) {
							loadedPT.setAcceptability(GB_ENG_LANG_REFSET, Acceptability.ACCEPTABLE);
						}
						//The local copy may already be acceptable, so mark as dirty to force this state to TS
						loadedPT.setDirty(ENGLISH_DIALECTS);
						subComponentsMoved = true;
					}
				}
			}
		}
		validatePreferredTermsInLanguageRefsets(c);
		return subComponentsMoved;
	}

	private void validatePreferredTermsInLanguageRefsets(Concept c) throws TermServerScriptException {
		if (c.getId().equals("158791000000107")) {
			LOGGER.info("Debug");
		}
		// Ensure that the concept has one preferred synonym + FSN in both en-gb and en-us.
		if (validateLangResetEntryCount(c, false, DescriptionType.SYNONYM) &&
				validateLangResetEntryCount(c, false, DescriptionType.FSN)) {
			return;
		}

		// If it does NOT, then loop through preferred terms in knownMapToCoreLangRefsets and,
		// where en-gb/en-us langrefset entries exist for the same description, upgrade them from acceptable to preferred.
		for (String localAuthoritativeRefset : knownMapToCoreLangRefsets) {
			for (Description description : c.getDescriptions(ActiveState.ACTIVE)) {
				if (description.getType() != DescriptionType.SYNONYM || !description.isPreferred(localAuthoritativeRefset)) {
					continue;
				}

				description.setAcceptability(GB_ENG_LANG_REFSET, Acceptability.PREFERRED);
				description.setAcceptability(US_ENG_LANG_REFSET, Acceptability.PREFERRED);
				description.setDirty();
				report(c, Severity.MEDIUM, ReportActionType.LANG_REFSET_CREATED, "US + GB Acceptability brought into line with : "+localAuthoritativeRefset+" reference set");
			}
		}

		// Re-run the check a 2nd time and output a HIGH warning if it has not been possible to determine the preferred terms.
		validateLangResetEntryCount(c, true, DescriptionType.SYNONYM);
		validateLangResetEntryCount(c, true, DescriptionType.FSN);
	}

	// Both the FSN and one synonym should be marked as preferred in both
	// the en-gb and en-us language reference sets.
	private boolean validateLangResetEntryCount(Concept c, boolean logWarning, DescriptionType type) throws TermServerScriptException {
		int foundGB = 0;
		int foundUS = 0;
		boolean isValid = true;

		for (Description description : c.getDescriptions(ActiveState.ACTIVE)) {
			if (description.getType() == type) {
				if (description.isPreferred(GB_ENG_LANG_REFSET)) {
					foundGB++;
				}

				if (description.isPreferred(US_ENG_LANG_REFSET)) {
					foundUS++;
				}
			}
		}

		if (foundUS != 1 || foundGB != 1) {
			isValid = false;
			if (logWarning) {
				String msg = "Concept has unexpected langrefset count for type " + type + " : US = " + foundUS + ", GB = " + foundGB;
				report(c, Severity.HIGH, ReportActionType.VALIDATION_CHECK, msg, SnomedUtils.getDescriptionsToString(c));
			}
		}
		return isValid;
	}

	private void setDescriptionAndLangRefModule(Description d) {
		d.setModuleId(targetModuleId);
		d.setDirty();
		for (LangRefsetEntry l : d.getLangRefsetEntries()) {
			l.setModuleId(targetModuleId);
			l.setDirty();
		}
	}

	private void convertInferredRelsToAxiomEntry(Concept c) throws TermServerScriptException {
		try {
			AxiomRepresentation axiom = new AxiomRepresentation();
			axiom.setLeftHandSideNamedConcept(Long.parseLong(c.getConceptId()));
			axiom.setPrimitive(c.getDefinitionStatus().equals(DefinitionStatus.PRIMITIVE));
			Map<Integer, List<org.snomed.otf.owltoolkit.domain.Relationship>> relationshipMap = new HashMap<>();
			boolean includeIsA = true;
			for (RelationshipGroup g : c.getRelationshipGroups(CharacteristicType.INFERRED_RELATIONSHIP, includeIsA)) {
				relationshipMap.put(g.getGroupId(), g.getToolKitRelationships(gl.getMRCMAttributeRangeManager()));
			}
			axiom.setRightHandSideRelationships(relationshipMap);
			String axiomStr = axiomService.convertRelationshipsToAxiom(axiom);
			AxiomEntry axiomEntry = AxiomEntry.withDefaults(c, axiomStr);
			axiomEntry.setModuleId(targetModuleId);
			axiomEntry.setDirty();
			c.getAxiomEntries().add(axiomEntry);
		} catch (ConversionException e) {
			throw new TermServerScriptException(e);
		}
	}

	private String parentsToString(Concept c) {
		StringBuffer parentsStr = new StringBuffer();
		boolean firstParent = true;
		for (Concept p : c.getParents(CharacteristicType.STATED_RELATIONSHIP)) {
			if (!firstParent) {
				parentsStr.append(", ");
			} else {
				firstParent = false;
			}
			parentsStr.append(p.toString());
		}
		return parentsStr.toString();
	}
	
	private boolean moveAxiomToTargetModule(Concept c, AxiomEntry a, Concept conceptOnTS, List<Component> componentsToProcess) throws TermServerScriptException {
		boolean axiomRelationshipMoved = false;
		try {
			//Don't trust the local module, we might need to copy the data over anyway
			//if (a.getModuleId().equals(targetModuleId)) {
			//	return false;
			//}
			
			//If we already have the concept on the Terminology Server, perhaps we already have the axiom too,
			//despite what the local file claims
			if (!conceptOnTS.equals(NULL_CONCEPT)) {
				Axiom axiomOnTS = conceptOnTS.getClassAxiom(a.getId());
				//Has this axiom been modified compared to what's on the TS?
				if (axiomOnTS != null && (axiomOnTS.getEffectiveTime() == null 
					|| (a.getEffectiveTime() != null && a.getEffectiveTime().equals(axiomOnTS.getEffectiveTime())))) {
					//Only need to say something if we originally thought we were supposed to move this concept
					if (componentsToProcess.contains(c)) {
						report(conceptOnTS, Severity.MEDIUM, ReportActionType.NO_CHANGE, "Axiom already on server with same (or no) effective time", a.getId() + "\n" + a.getOwlExpression());
					}
					return false;
				}
			}
			
			if (!a.getModuleId().equals(SCTID_MODEL_MODULE)) {
				a.setModuleId(targetModuleId);
			}
			
			AxiomRepresentation axiomRepresentation = axiomService.convertAxiomToRelationships(a.getOwlExpression());
			if (axiomRepresentation != null) {
				Map<Concept, Concept> replacementsMadeMap = new HashMap<>();
				for (Relationship r : AxiomUtils.getRHSRelationships(c, axiomRepresentation)) {
					r.setAxiomEntry(a);
					if (moveRelationshipToTargetModule(r, conceptOnTS, componentsToProcess)) {
						axiomRelationshipMoved = true;
						a.setDirty();
					}
				}
				//Did we have to modify the axiom during transfer?  Alter the OWL string if so
				if (a.isDirty()) {
					//The OWL Service is tricky to set up because we'd need to tell it about which attribute types
					//should be role grouped, so we'll do a dirty search and replace instead.
					for (Map.Entry<Concept, Concept> entry : replacementsMadeMap.entrySet()) {
						a.setOwlExpression(a.getOwlExpression().replaceAll(":"+entry.getKey().getId(), ":"+entry.getValue().getId()));
					}
				}
			} else {
				LOGGER.warn ("No Axiom Representation found for {} : {}", c, a.getOwlExpression());
			}
		} catch (ConversionException e) {
			throw new TermServerScriptException("Failed to convert axiom for " + c , e);
		}
		
		//Check if there are axioms inactivated locally that need to be inactivated at the target
		for (AxiomEntry entry : c.getAxiomEntries()) {
			if (!entry.isActiveSafely()) {
				if (!conceptOnTS.equals(NULL_CONCEPT)) {
					Axiom axiomOnTS = conceptOnTS.getClassAxiom(entry.getId());
					if (axiomOnTS != null && axiomOnTS.isActiveSafely()) {
						entry.setDirty();
					}
				}
			}
		}
		
		return axiomRelationshipMoved;
	}

	private boolean moveRelationshipToTargetModule(Relationship r, Concept conceptOnTS, List<Component> componentsToProcess) throws TermServerScriptException {
		//If we already have the concept on the Terminology Server, perhaps we already have the relationship too,
		//Despite what the local file claims
		if (!conceptOnTS.equals(NULL_CONCEPT)) {
			//Because axiom relationships don't have IDs we need to search for type/value
			if (!conceptOnTS.getRelationships(r).isEmpty()) {
				report(conceptOnTS, Severity.MEDIUM, ReportActionType.NO_CHANGE, "Relationship already on target server", r);
				return false;
			}
		} 
		//Switch the relationship.   Also switch both the type and the destination - will return if not needed
		r.setModuleId(targetModuleId);
		//And mark the relationship as dirty just in case we're moving content that's already in the target module.  
		r.setDirty();
		
		if (INCLUDE_DEPENDENCIES && !allModifiedConcepts.contains(r.getType())) {
			if (switchModule(r.getType(), componentsToProcess)) {
				//Is this an unexpected dependency?
				if (!componentsToProcess.contains(r.getType())) {
					incrementSummaryInformation(UNEXPECTED_DEPENDENCIES);
					addSummaryInformation("Unexpected type dependency: " + r.getType(), "");
				}
				//We've moved this concept now, list it so as not to try again
				allModifiedConcepts.add(r.getType());
			} else {
				//No need to try to switch this concept again
				noMoveRequired.add(r.getType());
			}
		}

		//Note that switching the target will also recursively work up the hierarchy as parents are also switched
		//up the hierarchy until a concept owned by the core module is encountered.
		moveRelationshipTarget(r, componentsToProcess);
		
		//If we didn't need to transfer the concept, then do report the movement of its subcomponents.
		if (!conceptOnTS.equals(NULL_CONCEPT)) {
			report(r.getSource(), Severity.MEDIUM, defaultAction, r, r.getId());
		}
		return true;
	}

	private void moveRelationshipTarget(Relationship r, List<Component> componentsToProcess/*, Map<Concept, Concept> replacementsMadeMap*/) throws TermServerScriptException {
		Concept target = r.getTarget();
		boolean isIsA = r.getType().equals(IS_A);
		String charTypeStr = r.getCharacteristicType().equals(CharacteristicType.STATED_RELATIONSHIP)?"Stated":"Inferred";
		//If we don't have a target, we'll assume that's a concrete value.  No need to check that.
		if (target != null && INCLUDE_DEPENDENCIES && !allModifiedConcepts.contains(target)) {
			//Don't worry about the target if it's on our to-do list anyway.
			if (!componentsToProcess.contains(target)) {
				//If our dependency is in the core module, then check - live - if it is active
				//because if not, we can't take this relationship.  Check we haven't just moved it there.
				if (target.getModuleId().equals(targetModuleId) && ! allModifiedConcepts.contains(target)) {
					Concept loadedTarget = loadConcept(target);
					//If this target is inactive, find an alternative target and create a replacement relationship
					//TODO in the stated form, we'll need to re-write the axiom if we see this!
					if (!loadedTarget.isActiveSafely()) {
						String reason = "Not Stated";
						InactivationIndicator ii = loadedTarget.getInactivationIndicator();
						if (ii == null) {
							LOGGER.warn("No active inactivation indicator for {}, used in {}", target, r.getSource());
						} else {
							reason = loadedTarget.getInactivationIndicator().toString();
						}
						Concept replacement = knownReplacements.get(loadedTarget);
						if (replacement == null) {
							replacement = getReplacement(PRIMARY_REPORT, r.getSource(), loadedTarget, isIsA);
							//We will probably not have loaded this concept via RF2 if the target has been replaced, so load from secondary source
							if (replacement != null) {
								replacement = loadConcept(replacement);
							}
						}
						
						if (replacement == null && isIsA) {
							report(r.getSource(), Severity.HIGH, ReportActionType.VALIDATION_CHECK, "Unable to find safe replacement for parent: " + loadedTarget + " doing without.");
						} else {
							String msg = "Target of " + r + " is inactive in MAIN due to " + reason;
							msg += ". Replacing with " + replacement;
							report(r.getSource(), Severity.HIGH, ReportActionType.VALIDATION_CHECK, msg);
							target = replacement;
							Relationship newRel = new Relationship(r.getSource(),r.getType(), replacement, r.getGroupId());
							//Ensure it gets allocated to the same Axiom
							newRel.setAxiomEntry(r.getAxiomEntry());
							newRel.setModuleId(targetModuleId);
							newRel.setDirty();
							//Don't need IDs for axiom-based relationships
							if (!r.fromAxiom()) {
								newRel.setRelationshipId(relIdGenerator.getSCTID());
							}
							r.getSource().addRelationship(newRel);
						}
						r.getSource().removeRelationship(r, r.fromAxiom());
					}
				}
				//Again will recursively switch all dependencies as we're switching a concept here
				if (switchModule(target, componentsToProcess)) {
					//Is this an unexpected dependency?
					if (!componentsToProcess.contains(target)) {
						incrementSummaryInformation(UNEXPECTED_DEPENDENCIES);
						addSummaryInformation("Unexpected target dependency: " + target, "");
						report(r.getSource(), Severity.HIGH, ReportActionType.INFO, "Unexpected dependency required in " + charTypeStr + " Modeling", target);
					}
				} else {
					//No need to try to switch this concept again
					noMoveRequired.add(target);
				}
			}
		}
	}

	@Override
	protected List<Component> loadLine(String[] lineItems) throws TermServerScriptException {
		//Do we have an FSN override to deal with?
		if (CONTAINS_REPLACEMENT_FSNS && lineItems.length > 1) {
			Concept c = gl.getConcept(lineItems[0]);
			replacementFSNs.put(c.getId(), lineItems[lineItems.length - 1]);
		}
		return super.loadLine(lineItems);
	}

	 private Concept loadConcept(Concept c) throws TermServerScriptException {
		//Do we already have this concept?
		Concept loadedConcept = loadedConcepts.get(c.getConceptId());
		if (loadedConcept == null) {
			loadedConcept = loadConcept(secondaryConnection, c, SECONDARY_CHECK_PATH);
			//If the concept was not found, that is OK because it means we don't already have it.
			if (loadedConcept == null || loadedConcept.getConceptId() == null) {
				loadedConcept = NULL_CONCEPT;
			}
			loadedConcepts.put(loadedConcept.getConceptId(), loadedConcept);
		}
		return loadedConcept;
	}

	private boolean moveDescriptionToTargetModule(Description d, Concept conceptOnTS) throws TermServerScriptException {
		Description descriptionOnTS;
		Concept c = gl.getConcept(d.getConceptId());
		
		//If we already have the concept on the Terminology Server, perhaps we already have the description too,
		//Despite what the local file claims
		boolean doShiftDescription = true;
		if (!conceptOnTS.equals(NULL_CONCEPT)) {
			descriptionOnTS = findMatchingDescription(d, conceptOnTS);
			if (descriptionOnTS != null 
					&& d.isActiveSafely() == descriptionOnTS.isActiveSafely()
					&& d.getTerm().equals(descriptionOnTS.getTerm())) {
				//Is it just down to a difference in langrefset entries?
				if (SnomedUtils.hasLangRefsetDifference(d.getId(), c, conceptOnTS)) {
					doShiftDescription = false;
				} else {
					report(conceptOnTS, Severity.MEDIUM, ReportActionType.NO_CHANGE, "Description already on server, identical even down to LangRefset", d);
					return false;
				}
			}
		}
		
		//If the data we have loaded shows US/GB variance then we don't want to clone&modify the US acceptability
		boolean usGbVariance = SnomedUtils.hasUsGbVariance(gl.getConcept(d.getConceptId()));
		
		if (doShiftDescription) {
			//First swap the module id, then add in the GB refset 
			d.setModuleId(targetModuleId);
			//Set dirty explicitly in case the source content is already in the expected module
			d.setDirty();
		}

		//We're also going to see if we have an enGB PT, because if that already exists
		//and THIS description is a PT in some other langrefset, then we don't want to promote it
		//rather, in that case, we'd map it to just being acceptable
		Description enGbPT = c.getPreferredSynonym(GB_ENG_LANG_REFSET);
		moveLangRefsetEntriesToTargetModule(d, usGbVariance, doShiftDescription, enGbPT);
		
		//If we didn't need to transfer the concept, then do report the movement of its subcomponents.
		if (!conceptOnTS.equals(NULL_CONCEPT)) {
			if (doShiftDescription) {
				report(c, Severity.MEDIUM, defaultAction, d, d.getId());
			} else {
				for (LangRefsetEntry l : d.getLangRefsetEntries()) {
					if (l.isDirty()) {
						report(c, Severity.MEDIUM, defaultAction, l, d);
					}
				}
			}
		}
		return true;
	}

	private void moveLangRefsetEntriesToTargetModule(Description d, boolean usGbVariance, boolean doShiftDescription, Description enGbPT) throws TermServerScriptException {
		//AU, for example, doesn't give language refset entries for FSNs
		if (d.isActiveSafely() && d.getLangRefsetEntries(ActiveState.ACTIVE, targetLangRefsetIds).isEmpty()) {
			createTargetLangRefsetEntries(d, enGbPT);
		} else {
			moveExistingLangRefsetEntries(d, usGbVariance, doShiftDescription, enGbPT);
		}

		//If Desc has been made inactive, take over the inactivation indicators
		if(!d.isActiveSafely()) {
			for (InactivationIndicatorEntry i : d.getInactivationIndicatorEntries()) {
				if (StringUtils.isEmpty(i.getEffectiveTime())) {
					i.setModuleId(targetModuleId);
					i.setDirty(); //Just in case we're missing this component rather than shifting module
				}
			}
		}
	}

	private void moveExistingLangRefsetEntries(Description d, boolean usGbVariance, boolean doShiftDescription, Description enGbPT) throws TermServerScriptException {
		//If we're doing a transfer within a module, we might also want to shift inactive langrefsets
		//to match inactivations of existing descriptions
		ActiveState activeStateSelection = INTRA_MODULE_EXTRACTION ? ActiveState.BOTH : ActiveState.ACTIVE;

		boolean hasUSLangRefset = false;
		for (LangRefsetEntry usEntry : d.getLangRefsetEntries(activeStateSelection, US_ENG_LANG_REFSET)) {
			hasUSLangRefset = true;
			//Only move if there's a difference
			//Note we cannot get LangRefsetEntries from TS because browser format only uses AcceptabilityMap
			if (doShiftDescription || StringUtils.isEmpty(usEntry.getEffectiveTime())) {
				moveExistingUSLangRefsetEntry(d, usEntry, usGbVariance);
			}
		}

		for (LangRefsetEntry gbEntry : d.getLangRefsetEntries(activeStateSelection, GB_ENG_LANG_REFSET)) {
			gbEntry.setModuleId(targetModuleId);
			gbEntry.setDirty(); //Just in case we're missing this component rather than shifting module
			//Do we need to copy the GB Langref as the US one?  Not if we detected us/gb variance originally
			//But we only need to worry about that if d is active
			if (!usGbVariance && !hasUSLangRefset && d.isActiveSafely()) {
				// This ensures existing langrefset entries are re-used if present, or a new one is created.
				d.setAcceptability(US_ENG_LANG_REFSET, SnomedUtils.translateAcceptability(gbEntry.getAcceptabilityId()));
			}
		}
	}

	private void moveExistingUSLangRefsetEntry(Description d, LangRefsetEntry usEntry, boolean usGbVariance) throws TermServerScriptException {
		usEntry.setModuleId(targetModuleId);
		usEntry.setDirty();
		if (d.isActiveSafely() && !usGbVariance && d.getLangRefsetEntries(ActiveState.ACTIVE, GB_ENG_LANG_REFSET).isEmpty()) {
			//Might be an inactive GB refset entry that we can reuse
			//In which case, bring it into line with the US value
			List<LangRefsetEntry> gbInactiveLangRefs = d.getLangRefsetEntries(ActiveState.INACTIVE, GB_ENG_LANG_REFSET);
			if (!gbInactiveLangRefs.isEmpty()) {
				LOGGER.debug("Reactivating GB langrefset entry {}", d.getDescriptionId());
				LangRefsetEntry gbEntry = gbInactiveLangRefs.get(0);
				gbEntry.setActive(true);
				gbEntry.setEffectiveTime(null);
				gbEntry.setModuleId(targetModuleId);
				gbEntry.setAcceptabilityId(usEntry.getAcceptabilityId());
				gbEntry.setDirty();
				d.addLangRefsetEntry(gbEntry);
			} else {
				//Otherwise, clone the US entry to use as GB
				LOGGER.debug("Adding gb entry cloned from US {}", d.getDescriptionId());
				d.setAcceptability(GB_ENG_LANG_REFSET, SnomedUtils.translateAcceptability(usEntry.getAcceptabilityId()));
			}
		}
	}

	private void createTargetLangRefsetEntries(Description d, Description enGbPT) throws TermServerScriptException {
		//The international edition, however, does PREF for FSNs
		String acceptability = SCTID_PREFERRED_TERM;
		if (d.getType().equals(DescriptionType.SYNONYM) &&
				(!d.isPreferred() || (d.isPreferred() && enGbPT != null && !d.equals(enGbPT)))) {
			acceptability = SCTID_ACCEPTABLE_TERM;
		}

		for (String refsetId : targetLangRefsetIds) {
			LangRefsetEntry entry = LangRefsetEntry.withDefaults(d, refsetId, acceptability);
			entry.setModuleId(targetModuleId);
			entry.setDirty();
			d.addAcceptability(entry);
		}
	}

	private Description findMatchingDescription(Description d, Concept conceptOnTS) {
		Description match = conceptOnTS.getDescription(d.getId());
		if (match != null) {
			return match;
		}
		
		for (Description m : conceptOnTS.getDescriptions()) {
			if (d.getTerm().contentEquals(m.getTerm()) ) {
				return m;
			}
		}
		return null;
	}

}
