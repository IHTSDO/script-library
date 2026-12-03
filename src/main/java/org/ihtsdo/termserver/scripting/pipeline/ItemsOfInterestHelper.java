package org.ihtsdo.termserver.scripting.pipeline;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

import org.apache.commons.io.FileUtils;
import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.termserver.scripting.pipeline.domain.ExternalConcept;
import org.ihtsdo.termserver.scripting.pipeline.domain.Part;
import org.ihtsdo.termserver.scripting.pipeline.template.TemplatedConcept;
import org.ihtsdo.termserver.scripting.pipeline.template.TemplatedConceptNull;
import org.snomed.otf.script.dao.Highlight;

/**
 * LE-195 Items of interest are external identifiers we want to follow through an import: were they imported, and if
 * not, why not.  They're specified in a file (one identifier per line, in the first column) and/or hard coded by the
 * import itself.  Each one gets one row on the Items of Interest tab: those accounted for first, then those that never
 * reached modelling, with the import's best guess as to why.
 */
public class ItemsOfInterestHelper implements ContentPipelineConstants {

	public static final String VIA_HARD_CODED = "hard coded";

	private static final String SUMMARY_CATEGORY = "Items of Interest";
	private static final String DELIMITER = ",\n";
	private static final String NOT_APPLICABLE = "N/A";

	private final ContentPipelineManager cpm;
	private final Map<String, Map<String, String>> reasonsByIdentifier = new TreeMap<>();
	private final Map<String, TemplatedConcept> modelled = new HashMap<>();
	private final Map<String, String> rejections = new HashMap<>();

	public ItemsOfInterestHelper(ContentPipelineManager cpm) {
		this.cpm = cpm;
	}

	/**
	 * The identifier is taken from the first column.  A first line with no digits in it is taken to be a header.
	 * The file's name is given as the reason, since readers of the report won't see the runtime arguments.
	 */
	public void loadItemsOfInterest(File file) throws TermServerScriptException {
		try {
			String fileName = file.getName();
			boolean firstLine = true;
			for (String line : FileUtils.readLines(file, StandardCharsets.UTF_8)) {
				String identifier = line.split("\t")[0].trim();
				boolean isHeader = firstLine && identifier.chars().noneMatch(Character::isDigit);
				firstLine = false;
				if (!identifier.isEmpty() && !isHeader) {
					addItemOfInterest(identifier, fileName, fileName);
				}
			}
		} catch (IOException e) {
			throw new TermServerScriptException("Failed to load items of interest from " + file, e);
		}
	}

	/**
	 * Hard coded items are those the import has added to its own ITEM_OF_INTEREST_MAP, with a reason such as a ticket key
	 */
	public void addHardCodedItemsOfInterest(Map<String, String> hardCodedItems) {
		hardCodedItems.forEach((identifier, reason) -> addItemOfInterest(identifier, VIA_HARD_CODED, reason));
	}

	private void addItemOfInterest(String identifier, String mechanism, String reason) {
		reasonsByIdentifier.computeIfAbsent(identifier, k -> new LinkedHashMap<>()).put(mechanism, reason);
	}

	public Collection<String> getReasonsForInterest(String identifier) {
		Map<String, String> reasons = reasonsByIdentifier.get(identifier);
		return reasons == null ? Collections.emptyList() : reasons.values();
	}

	public void recordModelled(TemplatedConcept tc) {
		if (tc != null && reasonsByIdentifier.containsKey(tc.getExternalIdentifier())) {
			modelled.put(tc.getExternalIdentifier(), tc);
		}
	}

	/**
	 * For an item that never got as far as a templated concept, eg because it's not in the source file
	 */
	public void recordRejection(String identifier, String reason) {
		if (reasonsByIdentifier.containsKey(identifier)) {
			rejections.merge(identifier, reason, (a, b) -> a + DELIMITER + b);
		}
	}

	public void reportItemsOfInterest(int tabIdx) throws TermServerScriptException {
		Map<String, Integer> specified = new LinkedHashMap<>();
		Map<String, Integer> accountedFor = new LinkedHashMap<>();
		List<String> unaccountedFor = new ArrayList<>();
		for (Map.Entry<String, Map<String, String>> entry : reasonsByIdentifier.entrySet()) {
			String identifier = entry.getKey();
			boolean isAccountedFor = reportItemOfInterest(tabIdx, identifier, entry.getValue());
			if (!isAccountedFor) {
				unaccountedFor.add(identifier);
			}
			for (String mechanism : entry.getValue().keySet()) {
				specified.merge(mechanism, 1, Integer::sum);
				accountedFor.merge(mechanism, isAccountedFor ? 1 : 0, Integer::sum);
			}
		}

		//Post processing: list everything that never reached modelling, so we can hunt them down
		for (String identifier : unaccountedFor) {
			reportUnaccountedItem(tabIdx, identifier, reasonsByIdentifier.get(identifier));
		}

		for (Map.Entry<String, Integer> entry : specified.entrySet()) {
			String mechanism = entry.getKey();
			int accountedForCount = accountedFor.get(mechanism);
			String accountedForItem = "Items of Interest accounted for via " + mechanism;
			cpm.incrementSummaryCount(SUMMARY_CATEGORY, "Items of Interest specified via " + mechanism, entry.getValue());
			if (accountedForCount == entry.getValue()) {
				cpm.incrementSummaryCount(SUMMARY_CATEGORY, accountedForItem, accountedForCount);
			} else {
				//The highlighting increment counts one, so add the rest separately (which works for zero too)
				cpm.incrementSummaryCount(SUMMARY_CATEGORY, accountedForItem, Highlight.ORANGE);
				cpm.incrementSummaryCount(SUMMARY_CATEGORY, accountedForItem, accountedForCount - 1);
			}
		}
	}

	/**
	 * @return true if we know what happened to this item
	 */
	private boolean reportItemOfInterest(int tabIdx, String identifier, Map<String, String> reasons) throws TermServerScriptException {
		TemplatedConcept tc = modelled.get(identifier);
		String rejection = rejections.get(identifier);
		if (tc == null && rejection == null) {
			return false;
		}

		String template = tc == null ? NOT_APPLICABLE : tc.getClass().getSimpleName();
		cpm.report(tabIdx,
				identifier,
				String.join(DELIMITER, reasons.values()),
				getDisplayName(identifier),
				template,
				getOutcome(tc),
				getIssues(tc, rejection),
				getUnmappedParts(tc));
		return true;
	}

	private void reportUnaccountedItem(int tabIdx, String identifier, Map<String, String> reasons) throws TermServerScriptException {
		cpm.report(tabIdx,
				identifier,
				String.join(DELIMITER, reasons.values()),
				getDisplayName(identifier),
				NOT_APPLICABLE,
				"Not Accounted For",
				cpm.explainUnaccountedItem(identifier),
				"");
	}

	private String getDisplayName(String identifier) {
		ExternalConcept externalConcept = cpm.getExternalConcept(identifier);
		return externalConcept == null ? NOT_APPLICABLE : externalConcept.getLongDisplayName();
	}

	private String getOutcome(TemplatedConcept tc) {
		if (tc == null || !cpm.successfullyModelled.contains(tc)) {
			return "Not Imported";
		}
		return tc.getIterationIndicator() == null ? "Imported" : "Imported - " + tc.getIterationIndicator();
	}

	private String getIssues(TemplatedConcept tc, String rejection) {
		List<String> issues = new ArrayList<>();
		if (rejection != null) {
			issues.add(rejection);
		}

		if (tc instanceof TemplatedConceptNull && tc.getExternalConcept() != null) {
			issues.add("Does not meet criteria for template match - Property: " + tc.getExternalConcept().getProperty());
		}

		if (tc != null && tc.getConcept() != null && tc.getConcept().hasIssues()) {
			issues.add(tc.getConcept().getIssues(DELIMITER));
		}
		return String.join(DELIMITER, issues);
	}

	private String getUnmappedParts(TemplatedConcept tc) {
		if (tc == null) {
			return "";
		}
		List<String> unmappedParts = new ArrayList<>();
		for (String partNum : tc.getUnmappedParts()) {
			Part part = cpm.getPart(partNum);
			unmappedParts.add(part == null ? "Part Not Known - " + partNum : part.getPartTypeName() + " | " + partNum + " | " + part.getPartName());
		}
		return String.join(DELIMITER, unmappedParts);
	}
}
