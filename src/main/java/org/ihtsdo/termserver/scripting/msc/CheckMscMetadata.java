package org.ihtsdo.termserver.scripting.msc;

import io.awspring.cloud.s3.InMemoryBufferingS3OutputStreamProvider;
import io.awspring.cloud.s3.PropertiesS3ObjectContentTypeResolver;
import io.awspring.cloud.s3.S3ProtocolResolver;
import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.otf.resourcemanager.ManualResourceConfiguration;
import org.ihtsdo.otf.resourcemanager.ResourceConfiguration;
import org.ihtsdo.otf.resourcemanager.ResourceManager;
import org.ihtsdo.termserver.scripting.JobClass;
import org.ihtsdo.termserver.scripting.domain.ExecutionOptions;
import org.ihtsdo.termserver.scripting.reports.TermServerReport;
import org.ihtsdo.termserver.scripting.util.UserInteractionHelper;
import org.snomed.module.storage.MetadataDiscrepancy;
import org.snomed.module.storage.ModuleStorageCoordinator;
import org.snomed.module.storage.ModuleStorageCoordinatorException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.snomed.otf.scheduler.domain.Job;
import org.springframework.core.io.DefaultResourceLoader;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * INFRA-18455 Check the metadata.json of packages in the MSC (snomed-versioned-content) against the packages
 * themselves and their locations, reporting every discrepancy.  The MSC is built on a read-only resource manager,
 * so nothing can be written.
 */
public class CheckMscMetadata extends TermServerReport implements JobClass {
	private static final Logger LOGGER = LoggerFactory.getLogger(CheckMscMetadata.class);

	private static final int SUMMARY = PRIMARY_REPORT;
	private static final int PACKAGES = SECONDARY_REPORT;
	private static final int DISCREPANCIES = TERTIARY_REPORT;

	private static final String BUCKET = "snomed-versioned-content";
	private static final String DEV = "dev";
	private static final String UAT = "uat";
	private static final String PROD = "prod";
	private static final String RUN_DETAILS = "Run details";
	private static final String QUESTION = "Question";
	private static final String PACKAGES_CHECKED = "Packages checked";
	private static final String PACKAGES_CLEAN = "Packages with no discrepancies";
	private static final String DISCREPANCY_TYPE = "Discrepancies by type";

	//The derivative packages, which for a time were published under the code system INT
	private static final String DERIVATIVE_MODULES = "_(1119411007|1119414004|1157359004|1303956008|715152001|718292005"
			+ "|721230008|827022005|466707005|784009001|816211006|890195008|999991001000101)/";

	private final UserInteractionHelper ui = new UserInteractionHelper(this);
	//Recorded as asked, then written to the Summary tab once it exists
	private final List<String[]> runDetails = new ArrayList<>();

	private String mscEnvironment;
	private List<String> directories;
	private Pattern locationFilter;

	public static void main(String[] args) throws TermServerScriptException {
		new CheckMscMetadata().standardExecution(args, new ExecutionOptions().withNoSnapshotImport().withNoProjectRequired());
	}

	@Override
	public Job getJob() {
		return null;
	}

	@Override
	protected void init(String[] args) throws TermServerScriptException {
		super.init(args);
		mscEnvironment = ask("MSC environment (dev, uat or prod)", DEV).toLowerCase();
		String defaultDirectories = String.join(",", readDirectoriesFor(mscEnvironment));
		directories = Arrays.stream(ask("Directories to check", defaultDirectories).split(","))
				.map(String::trim)
				.filter(d -> !d.isEmpty())
				.toList();

		boolean checkAll = ui.askYesNo("Check every package (downloads each one, International Editions included)", false);
		runDetails.add(new String[] {QUESTION, "Check every package?", checkAll ? "Y" : "N"});
		if (!checkAll) {
			locationFilter = Pattern.compile(ask("Only package locations matching", DERIVATIVE_MODULES));
		}
	}

	private String ask(String label, String defaultValue) {
		String answer = ui.askWithDefault(label, defaultValue);
		runDetails.add(new String[] {QUESTION, label + "?", answer});
		return answer;
	}

	private List<String> readDirectoriesFor(String environment) {
		return switch (environment) {
			case PROD -> List.of(PROD);
			case UAT -> List.of(UAT, PROD);
			default -> List.of(DEV, PROD);
		};
	}

	@Override
	public void postInit() throws TermServerScriptException {
		postInit(new String[] {"Summary", "Packages", "Discrepancies"},
				new String[] {"Category, Item, Value, , , ",
						"Location, Code System, Module, Effective Time, Discrepancies, Types",
						"Location, Code System, Module, Effective Time, Type, Detail"});
		summaryTabIdx = SUMMARY;
		runDetails.add(0, new String[] {RUN_DETAILS, "Bucket", BUCKET});
		for (String[] detail : runDetails) {
			report(SUMMARY, (Object[]) detail);
		}
		for (String directory : directories) {
			initialiseSummaryCount(PACKAGES_CHECKED, directory);
			initialiseSummaryCount(PACKAGES_CLEAN, directory);
		}
	}

	@Override
	public void runJob() throws TermServerScriptException {
		try (S3Client awsClient = S3Client.create()) {
			ModuleStorageCoordinator msc = createReadOnlyMsc(awsClient);
			for (String directory : directories) {
				checkDirectory(msc, directory);
			}
		} catch (ModuleStorageCoordinatorException e) {
			throw new TermServerScriptException("Failed to check MSC metadata", e);
		} finally {
			reportSummaryCounts(SUMMARY);
		}
	}

	private void checkDirectory(ModuleStorageCoordinator msc, String directory) throws ModuleStorageCoordinatorException, TermServerScriptException {
		LOGGER.info("Checking metadata in {}/{}", BUCKET, directory);
		Map<String, List<MetadataDiscrepancy>> discrepanciesByLocation = msc.checkMetadata(directory, locationFilter);
		for (Map.Entry<String, List<MetadataDiscrepancy>> entry : discrepanciesByLocation.entrySet()) {
			String[] parts = splitLocation(entry.getKey());
			List<MetadataDiscrepancy> discrepancies = entry.getValue();
			String types = discrepancies.stream()
					.map(d -> d.getType().name())
					.distinct()
					.collect(Collectors.joining("\n"));
			report(PACKAGES, entry.getKey(), parts[0], parts[1], parts[2], discrepancies.size(), types);
			incrementSummaryCount(PACKAGES_CHECKED, directory);
			if (discrepancies.isEmpty()) {
				incrementSummaryCount(PACKAGES_CLEAN, directory);
			}
			for (MetadataDiscrepancy d : discrepancies) {
				report(DISCREPANCIES, entry.getKey(), parts[0], parts[1], parts[2], d.getType().name(), d.getDetail());
				incrementSummaryCount(DISCREPANCY_TYPE, d.getType().name());
			}
		}
	}

	/**
	 * @return code system, module and effective time from a location such as prod/INT_715152001/20250101
	 */
	private String[] splitLocation(String location) {
		String[] segments = location.split("/");
		String folder = segments[1];
		int underscore = folder.lastIndexOf('_');
		return new String[] {folder.substring(0, underscore), folder.substring(underscore + 1), segments[2]};
	}

	private ModuleStorageCoordinator createReadOnlyMsc(S3Client awsClient) {
		DefaultResourceLoader resourceLoader = new DefaultResourceLoader();
		resourceLoader.addProtocolResolver(new S3ProtocolResolver(awsClient,
				new InMemoryBufferingS3OutputStreamProvider(awsClient, new PropertiesS3ObjectContentTypeResolver())));
		ResourceConfiguration.Cloud cloud = new ResourceConfiguration.Cloud(BUCKET, "");
		//Read only: any attempt to write throws
		ManualResourceConfiguration config = new ManualResourceConfiguration(true, true, null, cloud);
		ResourceManager remoteStorageManager = new ResourceManager(config, resourceLoader, awsClient);
		return switch (mscEnvironment) {
			case PROD -> ModuleStorageCoordinator.initProd(remoteStorageManager);
			case UAT -> ModuleStorageCoordinator.initUat(remoteStorageManager);
			default -> ModuleStorageCoordinator.initDev(remoteStorageManager);
		};
	}
}
