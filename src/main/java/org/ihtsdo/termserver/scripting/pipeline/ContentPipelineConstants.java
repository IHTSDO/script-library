package org.ihtsdo.termserver.scripting.pipeline;

public interface ContentPipelineConstants {

	enum ProcessingFlag {
		ALLOW_SPECIMEN, DROP_OUT, ALLOW_TECHNIQUE,
		MARK_AS_PRIMITIVE, ALLOW_BLANK_DIVISOR, EXPECT_BLANK_COMPONENT,
		ALTERNATIVE_COMPONENT_SUPPLIED,
		SUPPRESS_METHOD_TERM, SUPPRESS_DIVISOR_TERM,
		SPLIT_TO_GROUP_PER_COMPONENT, ALLOW_UNMODELLED_COMPONENT,
		SUPPRESS_CHARACTERIZES_TERM, ALLOW_SPECIMEN_EXCEPT_CHARACTERIZES
	}

	int GROUP_1 = 1;

	String TAB_SUMMARY = "Summary";
	String TAB_MAP_ISSUES = "Map Issues";
	String TAB_MAP_STATS = "Map Stats";
	String TAB_MODELING_ISSUES = "Modeling Issues";
	String TAB_PROPOSED_MODEL_COMPARISON = "Proposed Model Comparison";
	String TAB_MAP_ME = "Map Me!";
	String TAB_IMPORT_STATUS = "Import Status";
	String TAB_STATS = "Property Stats";
	String TAB_ITEMS_OF_INTEREST = "Items of Interest";
	String ITEMS_OF_INTEREST_COLUMNS = "Reason Included, Display Name, Template, Outcome, Issues, Unmapped Parts";

	int FILE_IDX_ITEMS_OF_INTEREST = 6;
	String NOT_IN_MAIN_FILE = "Not known in main external concept file";

	String NAME = "NAME";
}
