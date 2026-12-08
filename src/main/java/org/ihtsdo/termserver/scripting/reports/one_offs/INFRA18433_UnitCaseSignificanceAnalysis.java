package org.ihtsdo.termserver.scripting.reports.one_offs;

import org.ihtsdo.otf.exception.TermServerScriptException;
import org.ihtsdo.termserver.scripting.ReportClass;
import org.ihtsdo.termserver.scripting.TermServerScript;
import org.ihtsdo.termserver.scripting.domain.Concept;
import org.ihtsdo.termserver.scripting.domain.Description;
import org.ihtsdo.termserver.scripting.domain.Relationship;
import org.ihtsdo.termserver.scripting.reports.TermServerReport;
import org.ihtsdo.termserver.scripting.util.SnomedUtils;
import org.snomed.otf.scheduler.domain.*;
import org.snomed.otf.scheduler.domain.Job.ProductionStatus;
import org.snomed.otf.script.dao.ReportSheetManager;

import java.util.*;
import java.util.stream.Collectors;

/**
 * INFRA-18433 For each unit of measure, list its descriptions alongside their case significance,
 * whether the unit is used as an attribute value (in any concept, and in a drug concept),
 * and whether each description starts with a lower case spelled out unit word (eg milligram)
 * as opposed to an abbreviation (eg mg).
 */
public class INFRA18433_UnitCaseSignificanceAnalysis extends TermServerReport implements ReportClass {

	private static final String UNIT_OF_MEASURE = "767524001"; // |Unit of measure (qualifier value)|
	private static final String UNIT_OF_PRESENTATION = "732935002"; // |Unit of presentation (qualifier value)|
	private static final String LINE_DELIMITER = ",\n";
	private static final String YES = "Y";
	private static final String NO = "N";
	private static final String CHECK = "Check";

	//Spelled out unit words, as they'd appear as the first word of a description.
	//Plurals are matched by dropping a trailing 's'.  Words that look spelled out but aren't listed are reported as "Check"
	private static final Set<String> SPELLED_OUT_UNIT_WORDS = Set.of(
			"gram", "kilogram", "milligram", "microgram", "nanogram", "picogram", "femtogram",
			"litre", "liter", "kilolitre", "kiloliter", "decilitre", "deciliter", "centilitre", "centiliter",
			"millilitre", "milliliter", "microlitre", "microliter", "nanolitre", "nanoliter", "picolitre", "picoliter", "femtolitre", "femtoliter",
			"metre", "meter", "kilometre", "kilometer", "centimetre", "centimeter", "millimetre", "millimeter",
			"micrometre", "micrometer", "nanometre", "nanometer",
			"mole", "millimole", "micromole", "nanomole", "picomole", "femtomole",
			"second", "millisecond", "microsecond", "minute", "hour", "day", "week", "month", "year",
			"kelvin", "ampere", "candela", "becquerel", "kilobecquerel", "megabecquerel", "gigabecquerel",
			"gray", "milligray", "sievert", "millisievert", "joule", "kilojoule", "watt", "volt", "millivolt",
			"pascal", "kilopascal", "hertz", "newton", "katal", "coulomb", "ohm", "tesla",
			"unit", "international", "kilounit", "milliunit", "microunit",
			"equivalent", "milliequivalent", "osmole", "milliosmole", "calorie", "kilocalorie",
			"percent", "degree");

	private static final int SUMMARY = 0;
	private static final int UNITS_TAB = 1;

	//Summary categories are listed alphabetically, hence the numbering
	private static final String UNITS = "1. Units of measure";
	private static final String UNITS_SPELLED_OUT = "2. Units with a lower case spelled out description";
	private static final String DESCRIPTIONS_SPELLED_OUT = "3. Lower case spelled out descriptions, by case significance";
	private static final String ALL = "All";
	private static final String USED_AS_ATTRIBUTE = "Used as attribute value";
	private static final String USED_IN_DRUG = "Used in drug concept";
	private static final String WITH_CS = "With a spelled out description marked CS";
	private static final String WITH_CS_USED_IN_DRUG = "With a spelled out description marked CS, used in drug concept";
	private static final String WITH_CHECK = "With a description to check for the spelled out list";

	private final Map<Concept, Concept> exampleUsageByUnit = new HashMap<>();
	private final Map<Concept, Integer> usageCountByUnit = new HashMap<>();
	private final Set<Concept> usedInDrugConcept = new HashSet<>();

	public static void main(String[] args) throws TermServerScriptException {
		TermServerScript.run(INFRA18433_UnitCaseSignificanceAnalysis.class, new HashMap<>(), args);
	}

	@Override
	public void init(JobRun run) throws TermServerScriptException {
		ReportSheetManager.setTargetFolderId(GFOLDER_ADHOC_REPORTS);
		super.init(run);
	}

	@Override
	public void postInit() throws TermServerScriptException {
		String[] columnHeadings = new String[] {
				"Category, Item, Value, , , ",
				"SCTID, FSN, SemTag, Descriptions, Case Significance, Used as Attribute Value, Used in Drug Concept, Lower Case Spelled Out, Review, Usage Count, Example Usage"};
		String[] tabNames = new String[] {
				"Summary",
				"Units of Measure"};
		super.postInit(tabNames, columnHeadings, false);
		summaryTabIdx = SUMMARY;
		report(SUMMARY, "Run details", "Project", project.getKey() + " on " + project.getBranchPath());
		for (String item : List.of(ALL, USED_AS_ATTRIBUTE, USED_IN_DRUG)) {
			initialiseSummaryCount(UNITS, item);
			initialiseSummaryCount(UNITS_SPELLED_OUT, item);
		}
		initialiseSummaryCount(UNITS_SPELLED_OUT, WITH_CS);
		initialiseSummaryCount(UNITS_SPELLED_OUT, WITH_CS_USED_IN_DRUG);
		initialiseSummaryCount(UNITS, WITH_CHECK);
		for (String caseSig : List.of("CS", "cI", "ci")) {
			initialiseSummaryCount(DESCRIPTIONS_SPELLED_OUT, caseSig);
		}
	}

	@Override
	public Job getJob() {
		return new Job()
				.withCategory(new JobCategory(JobType.REPORT, JobCategory.ADHOC_QUERIES))
				.withName("INFRA-18433 Unit Case Significance Analysis")
				.withDescription("For each unit of measure, lists its descriptions and their case significance, " +
						"whether it is used as an attribute value (in any concept, and in a drug concept), " +
						"and whether each description starts with a lower case spelled out unit word.")
				.withProductionStatus(ProductionStatus.HIDEME)
				.withParameters(new JobParameters())
				.withTag(INT)
				.build();
	}

	@Override
	public void runJob() throws TermServerScriptException {
		Set<Concept> units = new HashSet<>(gl.getConcept(UNIT_OF_MEASURE).getDescendants(NOT_SET));
		units.removeAll(gl.getConcept(UNIT_OF_PRESENTATION).getDescendants(NOT_SET, CharacteristicType.INFERRED_RELATIONSHIP, true));
		findAttributeUsage(units);
		try {
			for (Concept unit : SnomedUtils.sort(units)) {
				reportUnit(unit);
			}
		} finally {
			reportSummaryCounts(SUMMARY);
		}
	}

	private void findAttributeUsage(Set<Concept> units) throws TermServerScriptException {
		Set<Concept> drugConcepts = gl.getConcept(MEDICINAL_PRODUCT.getConceptId()).getDescendants(NOT_SET);
		for (Concept c : SnomedUtils.sort(gl.getAllConcepts())) {
			if (!c.isActiveSafely()) {
				continue;
			}
			for (Concept unit : getUnitsUsedAsAttributeValue(c, units)) {
				exampleUsageByUnit.putIfAbsent(unit, c);
				usageCountByUnit.merge(unit, 1, Integer::sum);
				if (drugConcepts.contains(c)) {
					usedInDrugConcept.add(unit);
				}
			}
		}
	}

	//A concept may use the same unit in several relationships, but is only counted once per unit
	private Set<Concept> getUnitsUsedAsAttributeValue(Concept c, Set<Concept> units) {
		Set<Concept> unitsUsed = new HashSet<>();
		for (Relationship r : c.getRelationships(CharacteristicType.INFERRED_RELATIONSHIP, ActiveState.ACTIVE)) {
			if (r.isNotConcrete() && !r.getType().equals(IS_A) && units.contains(r.getTarget())) {
				unitsUsed.add(r.getTarget());
			}
		}
		return unitsUsed;
	}

	private void reportUnit(Concept unit) throws TermServerScriptException {
		List<Description> descriptions = unit.getDescriptions(ActiveState.ACTIVE).stream()
				.filter(d -> !d.getType().equals(DescriptionType.TEXT_DEFINITION))
				.sorted(Comparator.comparing(Description::getType).thenComparing(Description::getTerm))
				.toList();
		String terms = descriptions.stream()
				.map(Description::getTerm)
				.collect(Collectors.joining(LINE_DELIMITER));
		String caseSignificances = descriptions.stream()
				.map(d -> SnomedUtils.translateCaseSignificanceFromEnum(d.getCaseSignificance()))
				.collect(Collectors.joining(LINE_DELIMITER));
		List<String> spelledOutFlags = descriptions.stream()
				.map(this::isLowerCaseSpelledOut)
				.toList();
		String spelledOut = String.join(LINE_DELIMITER, spelledOutFlags);
		String review = spelledOutFlags.contains(YES) || spelledOutFlags.contains(CHECK) ? YES : NO;
		String isUsed = exampleUsageByUnit.containsKey(unit) ? YES : NO;
		String isUsedInDrug = usedInDrugConcept.contains(unit) ? YES : NO;
		Concept exampleUsage = exampleUsageByUnit.get(unit);
		report(UNITS_TAB, unit, terms, caseSignificances, isUsed, isUsedInDrug, spelledOut, review, usageCountByUnit.getOrDefault(unit, 0), exampleUsage == null ? "" : exampleUsage.toString());
		countSummary(unit, descriptions, spelledOutFlags);
	}

	private void countSummary(Concept unit, List<Description> descriptions, List<String> spelledOutFlags) {
		boolean isUsed = exampleUsageByUnit.containsKey(unit);
		boolean isUsedInDrug = usedInDrugConcept.contains(unit);
		countUnit(UNITS, isUsed, isUsedInDrug);

		//A unit counts as spelled out if any of its descriptions is
		boolean hasSpelledOutCS = false;
		for (int i = 0; i < descriptions.size(); i++) {
			if (spelledOutFlags.get(i).equals(YES)) {
				CaseSignificance caseSig = descriptions.get(i).getCaseSignificance();
				incrementSummaryCount(DESCRIPTIONS_SPELLED_OUT, SnomedUtils.translateCaseSignificanceFromEnum(caseSig));
				hasSpelledOutCS |= caseSig.equals(CaseSignificance.ENTIRE_TERM_CASE_SENSITIVE);
			}
		}
		if (spelledOutFlags.contains(YES)) {
			countUnit(UNITS_SPELLED_OUT, isUsed, isUsedInDrug);
			if (hasSpelledOutCS) {
				incrementSummaryCount(UNITS_SPELLED_OUT, WITH_CS);
				if (isUsedInDrug) {
					incrementSummaryCount(UNITS_SPELLED_OUT, WITH_CS_USED_IN_DRUG);
				}
			}
		}
		if (spelledOutFlags.contains(CHECK)) {
			incrementSummaryCount(UNITS, WITH_CHECK);
		}
	}

	private void countUnit(String category, boolean isUsed, boolean isUsedInDrug) {
		incrementSummaryCount(category, ALL);
		if (isUsed) {
			incrementSummaryCount(category, USED_AS_ATTRIBUTE);
		}
		if (isUsedInDrug) {
			incrementSummaryCount(category, USED_IN_DRUG);
		}
	}

	private String isLowerCaseSpelledOut(Description d) {
		String firstWord = d.getTerm().split("[\\s/(]", 2)[0];
		if (firstWord.isEmpty() || !Character.isLowerCase(firstWord.charAt(0))) {
			return NO;
		}
		if (SPELLED_OUT_UNIT_WORDS.contains(firstWord) ||
				(firstWord.endsWith("s") && SPELLED_OUT_UNIT_WORDS.contains(firstWord.substring(0, firstWord.length() - 1)))) {
			return YES;
		}
		//Abbreviations are short, so a longer purely alphabetic word may be a spelled out unit we haven't listed
		return firstWord.length() > 4 && firstWord.chars().allMatch(Character::isLetter) ? CHECK : NO;
	}

}
