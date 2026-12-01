package org.ihtsdo.termserver.scripting.util;

import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.termserver.scripting.JobClass;
import org.ihtsdo.termserver.scripting.client.ReportingServerClient;
import org.ihtsdo.termserver.scripting.domain.ExecutionOptions;
import org.ihtsdo.termserver.scripting.reports.TermServerReport;
import org.snomed.otf.scheduler.domain.Job;
import org.snomed.otf.scheduler.domain.WhiteListedConcept;
import org.springframework.web.client.RestClientException;

import java.util.*;

/**
 * RP-1173 Make one report's whitelist (for one code system) in a target environment an exact copy of the same
 * whitelist in a source environment.  Entries only in the target are removed.  The source is the environment chosen
 * when the script starts, the target is then chosen from environments.txt, and all questions are asked before
 * anything is changed.
 */
public class CopyReportWhitelist extends TermServerReport implements JobClass {

	private static final int SUMMARY = PRIMARY_REPORT;
	private static final int DETAILS = SECONDARY_REPORT;
	private static final String RUN_DETAILS = "Run details";
	private static final String QUESTION = "Question";
	private static final String WHITELIST = "Whitelist";
	private static final String IN_SOURCE = "In source";
	private static final String IN_TARGET_BEFORE = "In target before";
	private static final String IN_TARGET_AFTER = "In target after";
	private static final String ADDED = "Added";
	private static final String ALREADY_PRESENT = "Already present";
	private static final String FSN_UPDATED = "FSN updated";
	private static final String REMOVED = "Removed";
	private static final String FAILED = "FAILED";
	private static final String RELEASE_ISSUES_REPORT = "Release Issues Report";

	private final UserInteractionHelper ui = new UserInteractionHelper(this);

	private String reportName;
	private String codeSystem;
	private String sourceUrl;
	private String targetUrl;
	private ReportingServerClient targetClient;
	private SortedMap<String, String> sourceFsnBySctId;
	private SortedMap<String, String> targetFsnBySctIdBefore;
	private boolean proceed;
	//Recorded as asked, then written to the Summary tab once it exists
	private final List<String[]> runDetails = new ArrayList<>();

	public static void main(String[] args) throws TermServerScriptException {
		new CopyReportWhitelist().standardExecution(args, new ExecutionOptions().withNoSnapshotImport().withNoProjectRequired());
	}

	@Override
	public Job getJob() {
		return null;
	}

	@Override
	protected void init(String[] args) throws TermServerScriptException {
		super.init(args);
		reportName = ask("Report whose whitelist to copy", RELEASE_ISSUES_REPORT);
		codeSystem = ask("Code system", WhitelistHelper.deriveCodeSystem(project.getBranchPath()));

		//The environment chosen when the script started is the one to copy from
		sourceUrl = url;
		runDetails.add(new String[] {RUN_DETAILS, "Source environment", sourceUrl});
		targetUrl = askTargetEnvironment();
		runDetails.add(new String[] {RUN_DETAILS, "Target environment", targetUrl});

		ReportingServerClient sourceClient = new ReportingServerClient(sourceUrl, getCookieFor(sourceUrl));
		targetClient = new ReportingServerClient(targetUrl, getCookieFor(targetUrl));
		sourceFsnBySctId = fetchWhiteList(sourceClient, sourceUrl);
		targetFsnBySctIdBefore = fetchWhiteList(targetClient, targetUrl);

		//Ask now, before anything is changed
		long toAdd = sourceFsnBySctId.keySet().stream().filter(s -> !targetFsnBySctIdBefore.containsKey(s)).count();
		long toRemove = targetFsnBySctIdBefore.keySet().stream().filter(s -> !sourceFsnBySctId.containsKey(s)).count();
		long toUpdate = sourceFsnBySctId.keySet().stream().filter(this::isFsnChanged).count();
		print(reportName + " whitelist for " + codeSystem + ": " + sourceFsnBySctId.size() + " in source, "
				+ targetFsnBySctIdBefore.size() + " in target\n");
		if (toAdd + toRemove + toUpdate == 0) {
			print("Target already matches source - nothing to change\n");
			return;
		}
		String question = "Make the target an exact copy - add " + toAdd + ", remove " + toRemove
				+ ", update FSN of " + toUpdate;
		//Removing entries loses information, so make the user say so deliberately
		proceed = ui.askYesNo(question, toRemove == 0);
		runDetails.add(new String[] {QUESTION, question + "?", proceed ? "Y" : "N"});
	}

	private String ask(String label, String defaultValue) {
		String answer = ui.askWithDefault(label, defaultValue);
		runDetails.add(new String[] {QUESTION, label + "?", answer});
		return answer;
	}

	private String askTargetEnvironment() {
		while (true) {
			String chosen = ui.askEnvironment("Copy the whitelist from " + sourceUrl + " TO", getEnvironments(), null);
			if (!chosen.equals(sourceUrl)) {
				return chosen;
			}
			println("The target must differ from the source (" + sourceUrl + ")");
		}
	}

	/**
	 * Each environment has its own login, so reuse the script's cookie only for the environment it was given for
	 */
	private String getCookieFor(String envUrl) {
		if (envUrl.equals(url)) {
			return getAuthenticatedCookie();
		}
		return ui.askWithDefault("Authenticated cookie for " + envUrl, "");
	}

	@Override
	public void postInit() throws TermServerScriptException {
		postInit(new String[] {"Summary", "Details"},
				new String[] {"Category, Item, Value, , , ", "SCTID, FSN, Action, Detail, , "});
		summaryTabIdx = SUMMARY;
		for (String[] detail : runDetails) {
			report(SUMMARY, (Object[]) detail);
		}
		for (String item : new String[] {IN_SOURCE, IN_TARGET_BEFORE, ADDED, ALREADY_PRESENT, FSN_UPDATED, REMOVED, IN_TARGET_AFTER}) {
			initialiseSummaryCount(WHITELIST, item);
		}
	}

	@Override
	public void runJob() throws TermServerScriptException {
		try {
			copyWhiteList();
		} finally {
			reportSummaryCounts(SUMMARY);
		}
	}

	private void copyWhiteList() throws TermServerScriptException {
		incrementSummaryCount(WHITELIST, IN_SOURCE, sourceFsnBySctId.size());
		incrementSummaryCount(WHITELIST, IN_TARGET_BEFORE, targetFsnBySctIdBefore.size());

		SortedMap<String, String> targetFsnBySctIdAfter = targetFsnBySctIdBefore;
		if (proceed) {
			setTargetWhiteList();
			targetFsnBySctIdAfter = fetchWhiteList(targetClient, targetUrl);
		}
		incrementSummaryCount(WHITELIST, IN_TARGET_AFTER, targetFsnBySctIdAfter.size());

		boolean allApplied = reportEachConcept(targetFsnBySctIdAfter);
		if (!allApplied) {
			throw new TermServerScriptException("The target whitelist does not match the source after the update - see report");
		}
	}

	private void setTargetWhiteList() throws TermServerScriptException {
		Set<WhiteListedConcept> whiteList = new HashSet<>();
		for (Map.Entry<String, String> entry : sourceFsnBySctId.entrySet()) {
			WhiteListedConcept w = new WhiteListedConcept();
			w.setSctId(entry.getKey());
			w.setFsn(entry.getValue());
			whiteList.add(w);
		}
		try {
			targetClient.setWhiteListForReport(reportName, codeSystem, whiteList);
		} catch (RestClientException e) {
			throw new TermServerScriptException("Failed to update the " + describeWhiteList(targetUrl), e);
		}
	}

	/**
	 * One row per SCTID in either whitelist.  Where the change was made, check the target now holds what was intended.
	 * @return false if any change failed to take effect
	 */
	private boolean reportEachConcept(SortedMap<String, String> targetFsnBySctIdAfter) throws TermServerScriptException {
		boolean allApplied = true;
		SortedSet<String> allSctIds = new TreeSet<>(sourceFsnBySctId.keySet());
		allSctIds.addAll(targetFsnBySctIdBefore.keySet());
		for (String sctId : allSctIds) {
			String action = getAction(sctId);
			List<String> detail = new ArrayList<>();
			if (action.equals(FSN_UPDATED)) {
				detail.add("Was: " + targetFsnBySctIdBefore.get(sctId));
			}

			String countItem = action;
			boolean changeNeeded = !action.equals(ALREADY_PRESENT);
			if (changeNeeded && !proceed) {
				detail.add("Not applied - target unchanged");
				countItem = "Not applied - " + action;
			} else if (changeNeeded && !targetMatchesSource(sctId, targetFsnBySctIdAfter)) {
				allApplied = false;
				detail.add(0, FAILED + " - target not as expected after update");
				countItem = action + " " + FAILED;
			}

			String fsn = sourceFsnBySctId.getOrDefault(sctId, targetFsnBySctIdBefore.get(sctId));
			report(DETAILS, sctId, fsn, action, String.join("\n", detail));
			incrementSummaryCount(WHITELIST, countItem);
		}
		return allApplied;
	}

	private String getAction(String sctId) {
		if (!sourceFsnBySctId.containsKey(sctId)) {
			return REMOVED;
		} else if (!targetFsnBySctIdBefore.containsKey(sctId)) {
			return ADDED;
		} else if (isFsnChanged(sctId)) {
			return FSN_UPDATED;
		}
		return ALREADY_PRESENT;
	}

	private boolean targetMatchesSource(String sctId, SortedMap<String, String> targetFsnBySctIdAfter) {
		if (!sourceFsnBySctId.containsKey(sctId)) {
			return !targetFsnBySctIdAfter.containsKey(sctId);
		}
		return targetFsnBySctIdAfter.containsKey(sctId)
				&& Objects.equals(sourceFsnBySctId.get(sctId), targetFsnBySctIdAfter.get(sctId));
	}

	private boolean isFsnChanged(String sctId) {
		return targetFsnBySctIdBefore.containsKey(sctId)
				&& !Objects.equals(sourceFsnBySctId.get(sctId), targetFsnBySctIdBefore.get(sctId));
	}

	private SortedMap<String, String> fetchWhiteList(ReportingServerClient client, String envUrl) throws TermServerScriptException {
		SortedMap<String, String> fsnBySctId = new TreeMap<>();
		try {
			client.getWhiteListForReport(reportName, codeSystem)
					.forEach(w -> fsnBySctId.put(w.getSctId(), w.getFsn()));
		} catch (RestClientException e) {
			throw new TermServerScriptException("Failed to recover the " + describeWhiteList(envUrl), e);
		}
		return fsnBySctId;
	}

	private String describeWhiteList(String envUrl) {
		return reportName + " whitelist for " + codeSystem + " on " + envUrl;
	}
}
