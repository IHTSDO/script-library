package org.ihtsdo.termserver.scripting.delta;

import org.ihtsdo.termserver.scripting.util.MultiArchiveImporter;

/**
 * A DeltaGeneratorWithAutoImport whose archive is imported as a release patch, so rows keep the
 * effectiveTime they carry and replace whatever state the branch holds, even where it already has
 * that effectiveTime or a later one.  For generators that restore published state.
 * Note that a release patch import does not support deletions.
 */
public class DeltaGeneratorWithAutoPatchImport extends DeltaGeneratorWithAutoImport {

	//Snowstorm's special case allowing a patch to replace any effectiveTime
	private static final int PATCH_ANY_EFFECTIVE_TIME = -1;

	@Override
	protected MultiArchiveImporter createImporter() {
		MultiArchiveImporter patchImporter = super.createImporter();
		patchImporter.setPatchReleaseVersion(PATCH_ANY_EFFECTIVE_TIME);
		return patchImporter;
	}

	@Override
	protected String getImportDescription() {
		return "patch import";
	}
}
