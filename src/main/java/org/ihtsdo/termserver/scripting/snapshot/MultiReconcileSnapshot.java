package org.ihtsdo.termserver.scripting.snapshot;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.*;

import org.apache.commons.lang.time.DurationFormatUtils;
import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.otf.utils.ExceptionUtils;
import org.ihtsdo.termserver.scripting.GraphLoader;
import org.ihtsdo.termserver.scripting.domain.ExecutionOptions;
import org.ihtsdo.termserver.scripting.reports.TermServerReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * RP-440 / INFRA-18322 Runs ReconcileSnapshot against every code system in the Authoring Platform in turn,
 * headless and always as a dry run, then brings together each run's summary counts, one column per code system.
 * A code system whose run fails is recorded and skipped.  Each run's export is saved to ./snapshots and each
 * run produces its own processing report, as listed on the Run Details tab.
 */
public class MultiReconcileSnapshot extends TermServerReport {

	private static final Logger LOGGER = LoggerFactory.getLogger(MultiReconcileSnapshot.class);

	private static final int SUMMARY_TAB = PRIMARY_REPORT;
	private static final int RUN_DETAILS_TAB = SECONDARY_REPORT;

	private static final String INT = "INT";
	private static final String CODE_SYSTEM_PREFIX_PATH = "MAIN/SNOMEDCT-";

	//As listed by the Authoring Platform's /codesystems endpoint, 2026-12-11
	private static final String[] CODE_SYSTEM_BRANCHES = {
			"MAIN",
			"MAIN/SNOMEDCT-AT", "MAIN/SNOMEDCT-AU", "MAIN/SNOMEDCT-BE", "MAIN/SNOMEDCT-CH", "MAIN/SNOMEDCT-CSR",
			"MAIN/SNOMEDCT-DCM", "MAIN/SNOMEDCT-DEN", "MAIN/SNOMEDCT-DK", "MAIN/SNOMEDCT-EDQM", "MAIN/SNOMEDCT-EE",
			"MAIN/SNOMEDCT-ERA", "MAIN/SNOMEDCT-ES", "MAIN/SNOMEDCT-FR", "MAIN/SNOMEDCT-GEN", "MAIN/SNOMEDCT-GMDN",
			"MAIN/SNOMEDCT-GP", "MAIN/SNOMEDCT-GPS", "MAIN/SNOMEDCT-ICN", "MAIN/SNOMEDCT-IE", "MAIN/SNOMEDCT-IHE",
			"MAIN/SNOMEDCT-IPS", "MAIN/SNOMEDCT-KR", "MAIN/SNOMEDCT-LOINCEXT", "MAIN/SNOMEDCT-NCP", "MAIN/SNOMEDCT-NL",
			"MAIN/SNOMEDCT-NO", "MAIN/SNOMEDCT-NPU", "MAIN/SNOMEDCT-NUVA", "MAIN/SNOMEDCT-NZ", "MAIN/SNOMEDCT-ODO",
			"MAIN/SNOMEDCT-PDE", "MAIN/SNOMEDCT-SE", "MAIN/SNOMEDCT-SIMPLEX", "MAIN/SNOMEDCT-TM", "MAIN/SNOMEDCT-US",
			"MAIN/SNOMEDCT-VET", "MAIN/SNOMEDCT-VETTEST"
	};

	//Category -> Item -> Code system -> Count, sorted as ReconcileSnapshot sorts its own Summary tab
	private final Map<String, Map<String, Map<String, Integer>>> countsByCategory = new TreeMap<>();

	public static void main(String[] args) throws TermServerScriptException {
		new MultiReconcileSnapshot().standardExecution(args, new ExecutionOptions()
				.withNoProjectRequired()
				.withNoSnapshotImport());
	}

	@Override
	protected void init(String[] args) throws TermServerScriptException {
		for (int x = 0; x < args.length - 1; x++) {
			if (args[x].equals("-d") && !args[x + 1].equalsIgnoreCase("Y")) {
				throw new TermServerScriptException("MultiReconcileSnapshot only runs as a dry run - nothing is imported.  Remove '-d " + args[x + 1] + "'");
			}
		}
		super.init(args);
	}

	@Override
	public void postInit() throws TermServerScriptException {
		List<String> summaryHeadings = new ArrayList<>(List.of("Category", "Item"));
		Arrays.stream(CODE_SYSTEM_BRANCHES).map(this::getShortName).forEach(summaryHeadings::add);
		String[] columnHeadings = new String[] {
				String.join(", ", summaryHeadings),
				"Code System, Branch, Started, Time Taken, Outcome, Snapshot Saved, Processing Report"
		};
		String[] tabNames = new String[] {"Summary", "Run Details"};
		super.postInit(GFOLDER_RELEASE_QA, tabNames, columnHeadings, false);
	}

	@Override
	public void runJob() throws TermServerScriptException {
		try {
			for (String branchPath : CODE_SYSTEM_BRANCHES) {
				reconcileCodeSystem(branchPath);
			}
		} finally {
			reportSummary();
		}
	}

	private void reconcileCodeSystem(String branchPath) throws TermServerScriptException {
		String shortName = getShortName(branchPath);
		Date started = new Date();
		LOGGER.info("Reconciling {} ({}) - started {}", shortName, branchPath, started);
		ReconcileSnapshot reconciler = new ReconcileSnapshot();
		String outcome = "OK";
		try {
			//GraphLoader is a singleton, so clear out the previous code system's content
			GraphLoader.getGraphLoader().reset();
			reconciler.execute(new String[] {
					"-p", branchPath,
					"-headless", Integer.toString(envIndex),
					"-c", authenticatedCookie,
					"-d", "Y"});
		} catch (Exception e) {
			outcome = "FAILED: " + ExceptionUtils.getExceptionCause("ReconcileSnapshot failed", e);
			LOGGER.error("Reconciliation of {} failed, moving on to the next code system", shortName, e);
		} finally {
			//Collect whatever was counted, even if the run failed part way through
			recordCounts(shortName, reconciler.getSummaryCounts());
			long timeTaken = new Date().getTime() - started.getTime();
			File snapshot = reconciler.getExportedSnapshot();
			report(RUN_DETAILS_TAB, shortName, branchPath,
					new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(started),
					DurationFormatUtils.formatDuration(timeTaken, "HH:mm:ss"),
					outcome,
					snapshot == null ? "" : snapshot.getName(),
					getReportUrl(reconciler));
			flushFilesSoft();
		}
	}

	private String getReportUrl(ReconcileSnapshot reconciler) {
		//A run that failed early may not have got as far as creating its report
		try {
			String url = reconciler.getReportManager() == null ? null : reconciler.getReportManager().getUrl();
			return url == null ? "" : url;
		} catch (RuntimeException e) {
			return "";
		}
	}

	private void recordCounts(String shortName, Map<String, Map<String, Integer>> summaryCounts) {
		if (summaryCounts == null) {
			return;
		}
		summaryCounts.forEach((category, counts) -> counts.forEach((item, count) ->
				countsByCategory.computeIfAbsent(category, k -> new TreeMap<>())
						.computeIfAbsent(item, k -> new HashMap<>())
						.put(shortName, count)));
	}

	private void reportSummary() throws TermServerScriptException {
		for (Map.Entry<String, Map<String, Map<String, Integer>>> category : countsByCategory.entrySet()) {
			for (Map.Entry<String, Map<String, Integer>> item : category.getValue().entrySet()) {
				List<Object> row = new ArrayList<>(List.of(category.getKey(), item.getKey()));
				for (String branchPath : CODE_SYSTEM_BRANCHES) {
					Integer count = item.getValue().get(getShortName(branchPath));
					row.add(count == null ? "" : count);
				}
				report(SUMMARY_TAB, row.toArray());
			}
		}
	}

	private String getShortName(String branchPath) {
		return branchPath.startsWith(CODE_SYSTEM_PREFIX_PATH) ? branchPath.substring(CODE_SYSTEM_PREFIX_PATH.length()) : INT;
	}
}
