package org.ihtsdo.termserver.scripting.util;

import java.io.File;
import java.util.Arrays;

import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.otf.rest.client.RestClientException;
import org.ihtsdo.otf.rest.client.terminologyserver.pojo.Classification;
import org.ihtsdo.otf.rest.client.terminologyserver.pojo.Task;
import org.ihtsdo.termserver.scripting.TermServerScript;
import org.ihtsdo.termserver.scripting.client.TermServerClient.ImportType;
import org.ihtsdo.termserver.scripting.fixes.BatchFix;
import org.snomed.otf.script.dao.Highlight;
import org.snomed.otf.script.dao.ReportSheetManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Class to import a set of archives (found in a single directory) into a successive
 * set of tasks.  Specify -f argument for the directory and -p for the project
 * @author peter
 */
public class MultiArchiveImporter extends BatchFix {

	public enum MODE {TASK_PER_ARCHIVE, ALL_ARCHIVES_IN_ONE_TASK}

	private static final Logger LOGGER = LoggerFactory.getLogger(MultiArchiveImporter.class);

	private MODE mode = MODE.TASK_PER_ARCHIVE;

	public MultiArchiveImporter(TermServerScript clone) {
		super(clone);
	}

	private Task lastTaskCreated = null;

	private boolean existingTaskBeingUsed = false;

	//Optional overrides for the task created to hold the import
	private String taskSummary = null;
	private String taskNotes = null;

	//Callers sharing their report manager may need the import results written to a tab of their own
	private int reportTabIdx = PRIMARY_REPORT;

	//When set, archives are imported as a release patch, so rows keep their effectiveTime (-1 = replace any)
	private Integer patchReleaseVersion;

	public static void main(String[] args) throws TermServerScriptException {
		MultiArchiveImporter importer = new MultiArchiveImporter(null);
		try {
			ReportSheetManager.setTargetFolderId(GFOLDER_BATCH_IMPORTS);
			importer.taskPrefix = "";  //No need for a trailing space
			importer.classifyTasks = false;
			importer.allowDirectoryInputFile = true;
			importer.init(args);
			importer.postInit(null, new String[]{"Task, Archive, User, Result"}, false);
			importer.importArchives();
		} finally {
			importer.finish();
		}
	}

	private void importArchives() throws TermServerScriptException {
		importArchives(getInputFile());
	}

	public void importArchives(File directory) throws TermServerScriptException {
		String limitStr = processingLimit == NOT_SET ? "all" : processingLimit + "";
		LOGGER.info("Processing {} archives in {}", limitStr, directory);
		String[] dirListing = directory.list();
		Arrays.sort(dirListing, NumberAwareStringComparator.INSTANCE);
		int archivesProcessed = 0;
		for (String archiveStr : dirListing) {
			File thisArchive = new File(directory + File.separator + archiveStr);

			if (thisArchive.getPath().endsWith(".zip")) {
				archivesProcessed++;
				boolean stopHere = importArchiveOrStop(thisArchive, archivesProcessed);
				if (stopHere) {
					break;
				}
			} else {
				LOGGER.info("Skipping non archive: {}", thisArchive);
			}
		}

		if (classifyTasks && mode == MODE.ALL_ARCHIVES_IN_ONE_TASK) {
			classify(lastTaskCreated);
		}
	}

	public boolean importArchiveOrStop(File thisArchive, int archivesProcessed) throws TermServerScriptException {
		boolean stopHere = false;
		if (archivesProcessed < restartFromTask) {
			LOGGER.info("Skipping archive {} as we're restarting from task {}", thisArchive, restartFromTask);
		} else {
			LOGGER.info("Processing: {}", thisArchive);
			importArchive(thisArchive);

			if (processingLimit != NOT_SET && archivesProcessed >= processingLimit) {
				LOGGER.info("Processing limit of {} reached.  Exiting.", processingLimit);
				stopHere = true;
			}
		}
		return stopHere;
	}

	public void importArchive(File thisArchive) throws TermServerScriptException {
		String result = "OK";
		Highlight highlight = null;
		Task task = mode == MODE.ALL_ARCHIVES_IN_ONE_TASK ? lastTaskCreated : null;
		try {
			if (task == null) {
				task = createImportTask(thisArchive);
			}

			if (!dryRun) {
				loadArchiveIntoTask(thisArchive, task);
				if (!existingTaskBeingUsed) {
					updateTask(task);
				}
				classifyIfRequired(task);
				//Only an archive actually loaded gets the green light, not a dry run's "OK"
				highlight = Highlight.GREEN;
			}
		} catch (Exception e) {
			LOGGER.error("Failure to import {}", thisArchive, e);
			result = e.toString();
		}
		String taskKey = task == null ? "N/A" : task.getKey();
		String assignedAuthor = task == null ? "N/A" : task.getAssignedAuthor();
		report(reportTabIdx, highlight, taskKey, thisArchive.getName(), assignedAuthor, result);
	}

	private Task createImportTask(File thisArchive) throws TermServerScriptException {
		Task task = new Task(null, getNextAuthor(), getNextReviewer());
		task.setProjectKey(project.getKey());
		lastTaskCreated = task;
		task.setSummary(taskSummary == null ? "Import " + thisArchive.getName() : taskSummary);
		taskHelper.createTask(task);
		return task;
	}

	private void loadArchiveIntoTask(File thisArchive, Task task) throws TermServerScriptException {
		if (patchReleaseVersion == null) {
			tsClient.importArchive(task.getBranchPath(), ImportType.DELTA, thisArchive);
		} else {
			tsClient.importReleasePatch(task.getBranchPath(), thisArchive, patchReleaseVersion);
		}
	}

	private void classifyIfRequired(Task task) throws TermServerScriptException {
		if (classifyTasks && mode == MODE.TASK_PER_ARCHIVE) {
			classify(task);
		}
	}

	private void classify(Task task) throws TermServerScriptException {
		try {
			LOGGER.info("Classifying {}", task);
			Classification classification = scaClient.classify(task.getKey());
			LOGGER.debug("{}", classification);
			tsClient.waitForCompletion(task.getBranchPath(), classification);
		} catch (RestClientException e) {
			throw new TermServerScriptException(e);
		}
	}

	public void setLastTaskCreated(String taskId) {
		lastTaskCreated = new Task(null, null, null);
		lastTaskCreated.setBranchPath(getProject().getBranchPath() + "/" + taskId);
		lastTaskCreated.setKey(taskId);
		existingTaskBeingUsed = true;
	}

	public void setMode(MODE mode) {
		this.mode = mode;
	}

	public void setPatchReleaseVersion(Integer patchReleaseVersion) {
		this.patchReleaseVersion = patchReleaseVersion;
	}

	public void setTaskSummary(String taskSummary) {
		this.taskSummary = taskSummary;
	}

	public void setTaskNotes(String taskNotes) {
		this.taskNotes = taskNotes;
	}

	/**
	 * The tab to write import results to (Task, Archive, User, Result).  Defaults to the primary tab.
	 */
	public void setReportTabIdx(int reportTabIdx) {
		this.reportTabIdx = reportTabIdx;
	}

	public Task getLastTaskCreated() {
		return lastTaskCreated;
	}

	/**
	 * Ask who the import task should be assigned to, keeping the current author if nothing is entered.
	 * Pass the calling script's helper, so the question is read through the same input as its other questions.
	 */
	public void promptForAuthor(UserInteractionHelper ui) {
		String currentAuthor = getAuthors() == null || getAuthors().isEmpty() ? "" : getAuthors().get(0);
		setAuthors(ui.askWithDefault("Assign to author", currentAuthor));
	}

	@Override
	protected String setTaskSummaryAndDescription(Task task) throws TermServerScriptException {
		if (taskNotes == null) {
			return super.setTaskSummaryAndDescription(task);
		}
		String taskDescription = "<p>" + taskNotes + "</p>" + asPerProcessingReport(getReportManager().getUrl());
		task.setDescription(taskDescription);
		return taskDescription;
	}
}