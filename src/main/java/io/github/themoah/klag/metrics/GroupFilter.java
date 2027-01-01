package io.github.themoah.klag.metrics;

import java.util.ArrayList;
import java.util.List;

/**
 * Decides whether a consumer group should be monitored based on
 * comma-separated include and exclude glob lists.
 *
 * <p>Semantics:
 * <ul>
 *   <li>Each input is split on {@code ,}; segments are trimmed; blank segments dropped.</li>
 *   <li>A bare {@code *} segment in the include list collapses the include to match-all.</li>
 *   <li>Group is accepted iff <em>(includes empty OR any include matches)</em>
 *       AND <em>no exclude matches</em>.</li>
 *   <li>Glob syntax: {@code *} = any chars, {@code ?} = single char. Every other
 *       character is literal — including regex metachars such as {@code |} and {@code .}.</li>
 * </ul>
 */
final class GroupFilter {

  private final List<String> includes;
  private final List<String> excludes;
  private final String includeRaw;
  private final String excludeRaw;

  GroupFilter(String includeCsv, String excludeCsv) {
    this.includeRaw = includeCsv;
    this.excludeRaw = excludeCsv;
    this.includes = parseList(includeCsv, true);
    this.excludes = parseList(excludeCsv, false);
  }

  boolean matches(String groupId) {
    for (String glob : excludes) {
      if (globMatches(glob, groupId)) {
        return false;
      }
    }
    if (includes.isEmpty()) {
      return true;
    }
    for (String glob : includes) {
      if (globMatches(glob, groupId)) {
        return true;
      }
    }
    return false;
  }

  String includeDescription() {
    return (includeRaw == null || includeRaw.isBlank()) ? "*" : includeRaw;
  }

  String excludeDescription() {
    return (excludeRaw == null || excludeRaw.isBlank()) ? "(none)" : excludeRaw;
  }

  /**
   * Splits {@code csv} on commas and keeps each non-blank, trimmed segment.
   * For the include list, presence of a bare {@code *} collapses to match-all (empty list).
   * The exclude list never collapses on {@code *} — a literal {@code *} there means "exclude everything".
   */
  private static List<String> parseList(String csv, boolean collapseOnStar) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    List<String> patterns = new ArrayList<>();
    for (String raw : csv.split(",")) {
      String segment = raw.trim();
      if (segment.isEmpty()) {
        continue;
      }
      if (collapseOnStar && segment.equals("*")) {
        return List.of();
      }
      patterns.add(segment);
    }
    return patterns;
  }

  /**
   * Whole-string glob match: {@code *} matches any run of characters, {@code ?} exactly one.
   *
   * <p>Not a regex on purpose: translating {@code *} to {@code .*} backtracks polynomially, so a
   * multi-wildcard filter such as {@code *-*-*-prod} stalled the collector for seconds on one
   * long, attacker-chosen group ID. This greedy matcher backtracks only to the last {@code *},
   * so it is O(glob x id) in the worst case and linear in practice.
   */
  static boolean globMatches(String glob, String id) {
    int g = 0;
    int i = 0;
    int star = -1;
    int resume = 0;
    while (i < id.length()) {
      // '*' first: a literal '*' in the group ID must not consume the glob's wildcard.
      if (g < glob.length() && glob.charAt(g) == '*') {
        star = g++;
        resume = i;
      } else if (g < glob.length() && (glob.charAt(g) == '?' || glob.charAt(g) == id.charAt(i))) {
        g++;
        i++;
      } else if (star >= 0) {
        g = star + 1;
        i = ++resume;
      } else {
        return false;
      }
    }
    while (g < glob.length() && glob.charAt(g) == '*') {
      g++;
    }
    return g == glob.length();
  }
}
