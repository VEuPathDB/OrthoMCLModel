package org.orthomcl.service.core.wsfplugin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.apache.log4j.Logger;
import org.gusdb.fgputil.db.SqlUtils;
import org.gusdb.fgputil.runtime.InstanceManager;
import org.gusdb.wdk.model.WdkModel;
import org.gusdb.wsf.plugin.AbstractPlugin;
import org.gusdb.wsf.plugin.PluginModelException;
import org.gusdb.wsf.plugin.PluginRequest;
import org.gusdb.wsf.plugin.PluginResponse;
import org.gusdb.wsf.plugin.PluginUserException;

/**
 * @author Jerric, modified by Cristina 2010 to add DNA motif
 * @created Jan 31, 2006
 */
// geneID could be an ORF or a genomic sequence depending on who uses the plugin
public class MotifPlugin extends AbstractPlugin {

  private static final Logger logger = Logger.getLogger(MotifPlugin.class);

  private static class Match {

    public String sourceId;
    public String locations;
    public int matchCount = 0;
    public String sequence;

    @Override
    public int hashCode() {
      return sourceId.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
      if (obj != null && obj instanceof Match) {
        Match match = (Match) obj;
        return sourceId.equals(match.sourceId);
      } else return false;
    }
  }

  private static final String PARAM_ORGANISM = "organism";
  private static final String PARAM_EXPRESSION = "motif_expression";

  // column definitions for returnd results
  private static final String COLUMN_SOURCE_ID = "full_id";
  private static final String COLUMN_LOCATIONS = "Locations";
  private static final String COLUMN_MATCH_COUNT = "MatchCount";
  private static final String COLUMN_SEQUENCE = "Sequence";

  private static final String CSS_MATCH = "motif-match";
  private static final int CONTEXT_LENGTH = 20;

  private static final Map<Character, String> SYMBOLS = new HashMap<Character, String>();
  static {
    SYMBOLS.put('0', "DE");
    SYMBOLS.put('1', "ST");
    SYMBOLS.put('2', "ILV");
    SYMBOLS.put('3', "FHWY");
    SYMBOLS.put('4', "KRH");
    SYMBOLS.put('5', "DEHKR");
    SYMBOLS.put('6', "AVILMFYW");
    SYMBOLS.put('7', "KRHDENQ");
    SYMBOLS.put('8', "CDEHKNQRST");
    SYMBOLS.put('9', "ACDGNPSTV");
    SYMBOLS.put('B', "AGS");
    SYMBOLS.put('Z', "ACDEGHKNQRST");
  }

  private WdkModel wdkModel;

  @Override
  public String[] getRequiredParameterNames() {
    return new String[] { PARAM_EXPRESSION, PARAM_ORGANISM };
  }

  @Override
  public String[] getColumns(PluginRequest request) {
    return new String[] { COLUMN_SOURCE_ID, COLUMN_LOCATIONS,
        COLUMN_MATCH_COUNT, COLUMN_SEQUENCE };
  }

  @Override
  public void validateParameters(PluginRequest request) {}

  @Override
  public int execute(PluginRequest request, PluginResponse response)
      throws PluginModelException, PluginUserException {
    logger.info("Invoking " + getClass().getSimpleName() + "...");

    Map<String, String> params = request.getParams();
    // create a column order map
    String[] orderedColumns = request.getOrderedColumns();
    Map<String, Integer> orders = new HashMap<String, Integer>();
    for (int i = 0; i < orderedColumns.length; i++)
      orders.put(orderedColumns[i], i);

    // get required parameters
    String organisms = params.get(PARAM_ORGANISM);
    String expression = params.get(PARAM_EXPRESSION);

    // translate the expression
    Pattern searchPattern = translateExpression(expression);

    // open the database and get a resultSet
    // Join on aa_sequence_id, the GUS-standard surrogate key -- not source_id,
    // which only equals sa.full_id for uniprot organisms. For every native
    // VEuPathDB organism, full_id is prefixed ("orthomcl_abbrev|gene_source_id"),
    // so aas.source_id = sa.full_id never matched and silently returned zero
    // rows for any native organism (e.g. the default, pfal).
    //
    // Also select sa.full_id itself, not aas.source_id: the "full_id" WDK
    // output column must be apidbtuning.SequenceAttributes.full_id (the
    // abbrev|gene_id form), not the raw, unprefixed dots.AaSequence.source_id --
    // otherwise motif search hits for native organisms carried an id that
    // didn't match the record's real full_id and couldn't resolve/link.
    String sql = "SELECT sa.full_id AS source_id, aas.sequence FROM dots.aasequence aas, apidbtuning.sequenceattributes sa "
        + " WHERE aas.taxon_id in (select distinct(aas.taxon_id) from apidb.organism og, dots.aasequence aas where aas.taxon_id = og.taxon_id) AND aas.aa_sequence_id = sa.aa_sequence_id "
        + " AND sa.taxon_abbreviation IN (" + organisms + ")";
    ResultSet resultSet = null;
    try {
      wdkModel = InstanceManager.getInstance(WdkModel.class, request.getProjectId());
      DataSource dataSource = wdkModel.getAppDb().getDataSource();
      resultSet = SqlUtils.executeQuery(dataSource, sql, "motif-search", 500);
      while (resultSet.next()) {
        String sourceId = resultSet.getString("source_id");
        String sequence = resultSet.getString("sequence");

        findMatches(response, searchPattern, sourceId, sequence, orders);
      }
      return 0;
    } catch (SQLException ex) {
      throw new PluginModelException(ex);
    } finally {
      SqlUtils.closeResultSetAndStatement(resultSet);
    }
  }

  private Pattern translateExpression(String expression) {
    boolean inSquareBraces = false, inCurlyBraces = false;
    StringBuilder builder = new StringBuilder();
    for (int i = 0; i < expression.length(); i++) {
      char ch = Character.toUpperCase(expression.charAt(i));
      boolean skipChar = false;
      if (ch == '{') inCurlyBraces = true;
      else if (ch == '}') inCurlyBraces = false;
      else if (ch == '[') inSquareBraces = true;
      else if (ch == ']') inSquareBraces = false;
      else if (!inCurlyBraces && SYMBOLS.containsKey(ch)) {
        // the char is not in any curly braces, and is a known code;
        // replace the char with the actual string.
        String replace = SYMBOLS.get(ch);
        if (!inSquareBraces) replace = "[" + replace + "]";
        builder.append(replace);
        skipChar = true;
      }
      if (!skipChar) builder.append(ch);
    }
    logger.debug("translated expression: " + builder);

    int option = Pattern.CASE_INSENSITIVE;
    return Pattern.compile(builder.toString(), option);
  }

  private void findMatches(PluginResponse response, Pattern searchPattern,
      String sourceId, String sequence, Map<String, Integer> orders) throws PluginModelException, PluginUserException
       {
    Match match = new Match();
    match.sourceId = sourceId;
    StringBuffer sbLoc = new StringBuffer();
    StringBuffer sbSeq = new StringBuffer();
    int prev = 0;

    Matcher matcher = searchPattern.matcher(sequence);
    while (matcher.find()) {
      int start = matcher.start();
      String location = getLocation(0, start, matcher.end() - 1, false);

      // add locations
      if (sbLoc.length() != 0) sbLoc.append(", ");
      sbLoc.append('(' + location + ')');

      // obtain the context sequence
      if ((matcher.start() - prev) <= (CONTEXT_LENGTH * 2)) {
        // no need to trim
        sbSeq.append(sequence.substring(prev, start));
      } else { // need to trim some
        if (prev != 0)
          sbSeq.append(sequence.substring(prev, prev + CONTEXT_LENGTH));
        sbSeq.append("... ");
        sbSeq.append(sequence.substring(start - CONTEXT_LENGTH, start));
      }
      sbSeq.append("<font class=\"" + CSS_MATCH + "\">");
      sbSeq.append(sequence.substring(start, matcher.end()));
      sbSeq.append("</font>");
      prev = matcher.end();
      match.matchCount++;
    }
    if (match.matchCount == 0) return;

    // grab the last context
    if ((prev + CONTEXT_LENGTH) < sequence.length()) {
      sbSeq.append(sequence.substring(prev, prev + CONTEXT_LENGTH));
      sbSeq.append("... ");
    } else {
      sbSeq.append(sequence.substring(prev));
    }
    match.locations = sbLoc.toString();
    match.sequence = sbSeq.toString();
    addMatch(response, match, orders);
  }

  private void addMatch(PluginResponse response, Match match,
      Map<String, Integer> orders) throws PluginModelException, PluginUserException  {
    String[] row = new String[orders.size()];

    row[orders.get(COLUMN_SOURCE_ID)] = match.sourceId;
    row[orders.get(COLUMN_LOCATIONS)] = match.locations;
    row[orders.get(COLUMN_MATCH_COUNT)] = Integer.toString(match.matchCount);
    row[orders.get(COLUMN_SEQUENCE)] = match.sequence;
    // logger.debug("result " + resultToString(result) + "\n");
    response.addRow(row);
  }

  private String getLocation(int length, int start, int stop, boolean reversed) {
    if (reversed) {
      int newStart = length - stop;
      stop = length - start;
      start = newStart;
    }
    String location = Integer.toString(start);
    if (start != stop) location += "-" + stop;
    return location;
  }
}
