package org.ihtsdo.termserver.scripting.delta;

import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.otf.utils.FileUtils;
import org.ihtsdo.otf.utils.StringUtils;
import org.ihtsdo.termserver.scripting.util.MultiArchiveImporter;
import org.ihtsdo.termserver.scripting.util.UserInteractionHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class DeltaGeneratorWithAutoImport extends DeltaGenerator {

	//Snowstorm's special case allowing a patch to replace any effectiveTime
	private static final int PATCH_ANY_EFFECTIVE_TIME = -1;

	protected String taskPrefix;
	protected MultiArchiveImporter importer;
	protected final UserInteractionHelper ui = new UserInteractionHelper(this);
	private File archive;
	private final List<File> archivesCreatedDuringThisRun = new ArrayList<>();

	protected void addArchiveCreated(File archive) {
		archivesCreatedDuringThisRun.add(archive);
	}

	protected List<File> getArchivesCreatedDuringThisRun() {
		return archivesCreatedDuringThisRun;
	}

	protected void importArchiveToTask(File archive) throws TermServerScriptException {
		this.archive = archive;
		importer = createImporter();
		boolean proceed = reviewSettingsWithUser();

		if (proceed) {
			importer.setTaskPrefix(taskPrefix);
			importer.importArchive(this.archive);
		}
	}

	private boolean reviewSettingsWithUser() throws TermServerScriptException {
		if (!checkProceed()) {
			return false;
		}

		promptForTaskPrefixIfNeeded();
		reviewArchiveNaming();
		reviewEnvironmentAndProject();
		reviewExistingTaskOption();
		reviewAuthor();

		return ui.askYesNo("Ready to " + getImportDescription() + " into a task in " + projectName, true);
	}

	protected MultiArchiveImporter createImporter() {
		MultiArchiveImporter newImporter = new MultiArchiveImporter(this);
		if (isPatchImport()) {
			newImporter.setPatchReleaseVersion(PATCH_ANY_EFFECTIVE_TIME);
		}
		return newImporter;
	}

	/**
	 * Override to return true to import the archive as a release patch, so rows keep the effectiveTime they carry
	 * and replace whatever state the branch holds, even where it already has that effectiveTime or a later one.
	 * For generators that restore published state.  Note that a release patch import does not support deletions.
	 */
	protected boolean isPatchImport() {
		return false;
	}

	protected String getImportDescription() {
		return isPatchImport() ? "patch import" : "import";
	}

	protected boolean checkProceed() {
		//Firstly, if we were running in dry run mode, then there's nothing to import, so we won't be proceeding
		if (isDryRun()) {
			LOGGER.warn("Dry run mode set, auto import skipped.");
			return false;
		}
		//Let's output the processing report so the user can review it before making decisions
		println("Processing Report: " + getReportManager().getUrl());

		return ui.askYesNo("Do you want to proceed with auto-import", true);
	}

	protected void promptForTaskPrefixIfNeeded() {
		//Quite often forget to set a task prefix, so let's prompt for it
		if (StringUtils.isEmpty(taskPrefix)) {
			taskPrefix = ui.askOptional("What INFRA/MSSP/XDS ticket are you working here");
		}
	}

	private void reviewArchiveNaming() throws TermServerScriptException {
		//Check if we're going to rename the file to be the task prefix, without overwriting a previous run's archive
		File renamed = FileUtils.findUnusedFileOrIncrement(new File(archive.getParentFile(), taskPrefix + ".zip"));
		if (ui.askYesNo("Rename " + archive.getName() + " to " + renamed.getName(), true)) {
			File oldFile = archive;
			archive = renamed;
			if (!oldFile.renameTo(archive)) {
				throw new TermServerScriptException("Failed to rename " + oldFile + " to " + archive);
			}
		}
	}

	protected void reviewEnvironmentAndProject() throws TermServerScriptException {
		if (!ui.askYesNo("Import into same environment", true)) {
			determineEnvironment(true);
			initialiseSnomedServiceClients();
		}

		//A source archive can't be imported into, so there's no current project to offer
		boolean useCurrentProject = !StringUtils.isEmpty(projectName)
				&& !projectName.endsWith(ZIP_EXTENSION)
				&& ui.askYesNo("Use current project - " + projectName, true);
		if (!useCurrentProject) {
			projectName = ui.askWithDefault("Import onto which project?", "");
		}
		//We might have changed the environment, so recopy state into importer
		importer.copyScriptState(this);
		importer.recoverProjectFromProjectName(projectName);
	}

	protected void reviewExistingTaskOption() {
		//Do we want to import onto an existing task?
		if (ui.askYesNo("Import onto an existing task", false)) {
			String taskKey = ui.askOptional("Please enter the task ID to import onto");
			if (!StringUtils.isEmpty(taskKey)) {
				importer.setLastTaskCreated(taskKey);
				importer.setMode(MultiArchiveImporter.MODE.ALL_ARCHIVES_IN_ONE_TASK);
			}
		}
	}

	protected void reviewAuthor() {
		importer.promptForAuthor(ui);
	}
}
