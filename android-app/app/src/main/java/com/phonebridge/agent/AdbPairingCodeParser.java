package com.phonebridge.agent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java extraction of the Wireless-debugging pairing code (and the
 * IP:port shown next to it) from the visible texts of the Settings pairing
 * screen. No Android dependencies so it can be unit-tested offline.
 *
 * A code is only accepted when the screen also carries pairing context:
 * pairing keywords (English or Arabic, incl. HyperOS wording such as
 * «إقران جهاز» / «كود الإقران» / «تصحيح الأخطاء عبر Wi-Fi»), or a valid
 * IPv4:port endpoint, which on its own is strong evidence of the pairing
 * screen even when the ROM's labels match no known keyword. An unrelated
 * 6-digit number elsewhere in Settings is never picked up.
 *
 * Ambiguity is never guessed away: candidates are scored by the strength of
 * the keyword in the text they appear in (strong phrase &gt; strong keyword
 * &gt; weak keyword &gt; elsewhere), and two distinct codes tied at the top
 * score reject the whole parse. Candidates equal to the endpoint port
 * (zero-padded or not), composed of the endpoint's IP octets, or taken from
 * a time-like text (12:34:56) are excluded before scoring, so they can
 * neither be chosen nor cause a rejection of the real code.
 */
public final class AdbPairingCodeParser {

    public static final class Result {
        public final String code;
        /** IPv4 host shown on screen, or "" when none was found. */
        public final String host;
        /** Pairing port shown on screen, or 0 when none was found. */
        public final int port;
        /**
         * True when pairing-screen context was detected (keywords and/or a
         * valid endpoint). Always true for a successful parse; use
         * {@link #hasPairingContext(List)} to probe a screen that produced
         * no result, e.g. for a «تم رصد شاشة الإقران» diagnostic.
         */
        public final boolean pairingContext;

        Result(String code, String host, int port) {
            this(code, host, port, true);
        }

        Result(String code, String host, int port, boolean pairingContext) {
            this.code = code;
            this.host = host;
            this.port = port;
            this.pairingContext = pairingContext;
        }
    }

    /**
     * A visible text plus a caller-supplied bonus weight, for callers that
     * know some views are more code-like than others (larger font, focused,
     * a dedicated code view...). The weight is a small tie-breaking bonus
     * added to the candidate score and is clamped to 0..3, so it can break
     * a tie between otherwise equal candidates but cannot outweigh a
     * strong-phrase match by much. Only weight views that genuinely look
     * more like the code; equal weights keep the never-guess behaviour.
     */
    public static final class WeightedText {
        public final String text;
        public final int weight;

        public WeightedText(String text, int weight) {
            this.text = text;
            this.weight = weight;
        }
    }

    // Keywords are matched against folded text (see foldForMatching):
    // lower-case, Arabic hamza/ة/ى variants folded, "wi-fi"/"wi fi" -> "wifi".
    // So «إقران» is listed as "اقران", «كود الإقران» as "كود الاقران", etc.

    /** Strongest phrases: a candidate in a text with one of these wins ties. */
    private static final String[] STRONG_PHRASES = {
            "wifi pairing code", "pairing code", "pair with device",
            "pair device", "pair with",
            "رمز اقران", "رمز الاقران", "رمز الاقتران",
            "كود الاقتران", "كود اقران", "كود الاقران",
            "اقران جهاز", "اقران الجهاز", "الاقتران",
    };

    /** Strong single keywords. */
    private static final String[] STRONG_KEYWORDS = {
            "pairing", "code",
            "اقتران", "اقران", "رمز", "كود", "مقترن",
    };

    /** Weak context: enough to accept a code, not enough to win a tie. */
    private static final String[] WEAK_KEYWORDS = {
            "wireless debugging", "wifi debugging", "debugging", "wireless",
            "via wifi", "عبر wifi", "واي فاي",
            "تصحيح الاخطاء", "تصحيح", "لاسلكي",
    };

    private static final int SCORE_STRONG_PHRASE = 4;
    private static final int SCORE_STRONG = 3;
    private static final int SCORE_WEAK = 2;
    private static final int SCORE_ELSEWHERE = 1;
    /** Six single-digit views are as distinctive as a strong-keyword text. */
    private static final int SCORE_SPLIT_VIEWS = SCORE_STRONG;

    private static final Pattern STANDALONE_CODE = Pattern.compile(
            "(?<!\\d)(?<!\\d[.\\-\\u2013\\u2014\\u2212\\u00B7\\u2022])(\\d{6})"
                    + "(?!\\d)(?![.\\-\\u2013\\u2014\\u2212\\u00B7\\u2022]\\d)");
    /** Spaced groups totalling six digits: "1 2 3 4 5 6", "123 456", "12 34 56". */
    private static final Pattern SPACED_CODE =
            Pattern.compile("(?<!\\d)(?<!\\d )\\d{1,3}(?: \\d{1,3})+(?!\\d)(?! \\d)");
    /**
     * Dash/dot-separated groups: "482-913", "48.29.13", "4-8-2-9-1-3",
     * "482 - 913". The match is maximal, so a longer separated sequence
     * ("482-913-7", an IP address) is consumed whole and then rejected on
     * total digit count instead of yielding a 6-digit sub-match.
     */
    private static final Pattern SEPARATED_CODE = Pattern.compile(
            "(?<!\\d)\\d{1,3}(?:\\s*[-\\u2013\\u2014\\u2212.\\u00B7\\u2022\\u066B]\\s*\\d{1,3})+(?!\\d)");
    private static final Pattern ENDPOINT = Pattern.compile(
            "(?<!\\d)(\\d{1,3})\\s*\\.\\s*(\\d{1,3})\\s*\\.\\s*(\\d{1,3})\\s*\\.\\s*(\\d{1,3})"
                    + "\\s*:\\s*(\\d{2,5})(?!\\d)");
    /** Clock-like text: "12:34", "12:34:56", "9:05 PM". Validated by range. */
    private static final Pattern TIME_LIKE = Pattern.compile(
            "(?<!\\d)(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?!\\d)");

    private AdbPairingCodeParser() {}

    /** Arabic-Indic (٠-٩), Eastern Arabic (۰-۹) and full-width digits -> ASCII. */
    public static String normalizeDigits(String text) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\u0660' && c <= '\u0669') {
                out.append((char) ('0' + (c - '\u0660')));
            } else if (c >= '\u06F0' && c <= '\u06F9') {
                out.append((char) ('0' + (c - '\u06F0')));
            } else if (c >= '\uFF10' && c <= '\uFF19') {
                out.append((char) ('0' + (c - '\uFF10')));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Digits only, after normalizing Arabic-Indic/Eastern digits. */
    public static String digitsOnly(String text) {
        return normalizeDigits(text).replaceAll("\\D", "");
    }

    /**
     * Whether the screen looks like the pairing screen: pairing keywords
     * (English/Arabic) or a valid IPv4:port endpoint. Additive diagnostic
     * for UI such as «تم رصد شاشة الإقران»; a true here does not guarantee
     * {@link #parse(List)} finds an unambiguous code.
     */
    public static boolean hasPairingContext(List<String> rawTexts) {
        List<String> texts = normalizeTexts(rawTexts);
        if (texts.isEmpty()) return false;
        return hasKeywordContext(texts) || !findEndpoints(texts).isEmpty();
    }

    /** Whether a valid IPv4:port endpoint is visible on the screen. */
    public static boolean hasEndpoint(List<String> rawTexts) {
        List<String> texts = normalizeTexts(rawTexts);
        return !texts.isEmpty() && !findEndpoints(texts).isEmpty();
    }

    /**
     * Parses the visible texts of a screen. Returns null when there is no
     * pairing context (keywords or endpoint), no unambiguous 6-digit code,
     * or the only candidates are part of longer numbers.
     */
    public static Result parse(List<String> rawTexts) {
        if (rawTexts == null) return null;
        List<WeightedText> weighted = new ArrayList<>(rawTexts.size());
        for (String raw : rawTexts) weighted.add(new WeightedText(raw, 0));
        return parseWeighted(weighted);
    }

    /** Weighted variant of {@link #parse(List)}; see {@link WeightedText}. */
    public static Result parseWeighted(List<WeightedText> rawTexts) {
        if (rawTexts == null || rawTexts.isEmpty()) return null;
        List<String> texts = new ArrayList<>();
        List<Integer> weights = new ArrayList<>();
        for (WeightedText raw : rawTexts) {
            if (raw == null || raw.text == null) continue;
            String text = normalizeText(raw.text);
            if (text.isEmpty()) continue;
            texts.add(text);
            weights.add(Math.max(0, Math.min(3, raw.weight)));
        }
        if (texts.isEmpty()) return null;

        List<Endpoint> endpoints = findEndpoints(texts);
        // A valid IPv4:port endpoint is strong evidence of the pairing
        // screen on its own, even with no known keyword (HyperOS labels).
        if (endpoints.isEmpty() && !hasKeywordContext(texts)) return null;

        // Mask endpoint and clock spans before extracting candidates, so
        // IP fragments ("192.168"), the port, and "12:34:56" never become
        // candidates. Their digit compositions are also excluded outright,
        // in case they are rendered again in a separate view.
        Set<String> excluded = new HashSet<>();
        List<String> masked = new ArrayList<>(texts);
        for (Endpoint endpoint : endpoints) {
            masked.set(endpoint.textIndex,
                    maskSpan(masked.get(endpoint.textIndex), endpoint.start, endpoint.end));
            addEndpointExclusions(excluded, endpoint);
        }
        for (int i = 0; i < masked.size(); i++) {
            masked.set(i, maskTimes(masked.get(i), excluded));
        }

        // code -> best score
        Map<String, Integer> candidates = new LinkedHashMap<>();
        for (int i = 0; i < texts.size(); i++) {
            int score = scoreForText(texts.get(i)) + weights.get(i);
            String text = masked.get(i);
            Matcher standalone = STANDALONE_CODE.matcher(text);
            while (standalone.find()) {
                addCandidate(candidates, standalone.group(1), score, excluded);
            }
            Matcher spaced = SPACED_CODE.matcher(text);
            while (spaced.find()) {
                String digits = spaced.group().replaceAll("\\D", "");
                if (digits.length() == 6) {
                    addCandidate(candidates, digits, score, excluded);
                }
            }
            Matcher separated = SEPARATED_CODE.matcher(text);
            while (separated.find()) {
                String digits = separated.group().replaceAll("\\D", "");
                if (digits.length() == 6) {
                    addCandidate(candidates, digits, score, excluded);
                }
            }
        }
        // Some ROMs render the code as six separate single-digit views.
        StringBuilder digitRun = new StringBuilder();
        int digitRunWeight = 0;
        for (int i = 0; i <= texts.size(); i++) {
            String text = i < texts.size() ? texts.get(i) : "";
            if (text.length() == 1 && Character.isDigit(text.charAt(0))) {
                digitRun.append(text);
                digitRunWeight = Math.max(digitRunWeight, weights.get(i));
            } else {
                if (digitRun.length() == 6) {
                    addCandidate(candidates, digitRun.toString(),
                            SCORE_SPLIT_VIEWS + digitRunWeight, excluded);
                }
                digitRun.setLength(0);
                digitRunWeight = 0;
            }
        }
        if (candidates.isEmpty()) return null;

        String code = null;
        int bestScore = 0;
        boolean ambiguous = false;
        for (Map.Entry<String, Integer> entry : candidates.entrySet()) {
            if (entry.getValue() > bestScore) {
                bestScore = entry.getValue();
                code = entry.getKey();
                ambiguous = false;
            } else if (entry.getValue() == bestScore) {
                ambiguous = true;
            }
        }
        if (code == null || ambiguous) return null;

        String host = endpoints.isEmpty() ? "" : endpoints.get(0).host;
        int port = endpoints.isEmpty() ? 0 : endpoints.get(0).port;
        return new Result(code, host, port, true);
    }

    private static void addCandidate(Map<String, Integer> candidates,
                                     String code, int score, Set<String> excluded) {
        if (excluded.contains(code)) return;
        Integer existing = candidates.get(code);
        if (existing == null || score > existing) {
            candidates.put(code, score);
        }
    }

    /** Digit normalization plus full-width colon and exotic spaces. */
    private static String normalizeText(String raw) {
        return normalizeDigits(raw)
                .replace('\uFF1A', ':')
                .replace('\u00A0', ' ')
                .replace('\u2009', ' ')
                .replace('\u202F', ' ')
                .trim();
    }

    private static List<String> normalizeTexts(List<String> rawTexts) {
        List<String> texts = new ArrayList<>();
        if (rawTexts == null) return texts;
        for (String raw : rawTexts) {
            if (raw == null) continue;
            String text = normalizeText(raw);
            if (!text.isEmpty()) texts.add(text);
        }
        return texts;
    }

    /**
     * Folding for keyword matching only: lower-case, Arabic letter variants
     * (إ/أ/آ -> ا, ة -> ه, ى -> ي), diacritics/tatweel removed, and
     * "wi-fi"/"wi fi" collapsed to "wifi" so ROM spelling variants match.
     */
    private static String foldForMatching(String text) {
        String lower = text.toLowerCase(Locale.ROOT)
                .replace("wi-fi", "wifi")
                .replace("wi fi", "wifi");
        StringBuilder out = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c == '\u0625' || c == '\u0623' || c == '\u0622' || c == '\u0671') {
                out.append('\u0627'); // إ أ آ ٱ -> ا
            } else if (c == '\u0629') {
                out.append('\u0647'); // ة -> ه
            } else if (c == '\u0649' || c == '\u0626') {
                out.append('\u064A'); // ى ئ -> ي
            } else if (c == '\u0624') {
                out.append('\u0648'); // ؤ -> و
            } else if (c == '\u0640' || (c >= '\u064B' && c <= '\u065F') || c == '\u0670') {
                // tatweel / diacritics: drop
            } else if (c == '-' || c == '\u2013' || c == '\u2014') {
                out.append(' ');
            } else {
                out.append(c);
            }
        }
        return out.toString().replaceAll("\\s+", " ");
    }

    private static boolean containsAny(String folded, String[] needles) {
        for (String needle : needles) {
            if (folded.contains(needle)) return true;
        }
        return false;
    }

    private static boolean hasKeywordContext(List<String> texts) {
        for (String text : texts) {
            String folded = foldForMatching(text);
            if (containsAny(folded, STRONG_PHRASES)
                    || containsAny(folded, STRONG_KEYWORDS)
                    || containsAny(folded, WEAK_KEYWORDS)) {
                return true;
            }
        }
        return false;
    }

    private static int scoreForText(String text) {
        String folded = foldForMatching(text);
        if (containsAny(folded, STRONG_PHRASES)) return SCORE_STRONG_PHRASE;
        if (containsAny(folded, STRONG_KEYWORDS)) return SCORE_STRONG;
        if (containsAny(folded, WEAK_KEYWORDS)) return SCORE_WEAK;
        return SCORE_ELSEWHERE;
    }

    private static final class Endpoint {
        final int textIndex;
        final int start;
        final int end;
        final String host;
        final int port;
        final int[] octets;

        Endpoint(int textIndex, int start, int end, String host, int port, int[] octets) {
            this.textIndex = textIndex;
            this.start = start;
            this.end = end;
            this.host = host;
            this.port = port;
            this.octets = octets;
        }
    }

    /** All valid IPv4:port endpoints (octets <= 255, port 1024..65535). */
    private static List<Endpoint> findEndpoints(List<String> texts) {
        List<Endpoint> endpoints = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            Matcher matcher = ENDPOINT.matcher(texts.get(i));
            while (matcher.find()) {
                int[] octets = new int[4];
                boolean valid = true;
                for (int o = 0; o < 4; o++) {
                    octets[o] = Integer.parseInt(matcher.group(o + 1));
                    if (octets[o] > 255) valid = false;
                }
                int port = Integer.parseInt(matcher.group(5));
                if (!valid || port < 1024 || port > 65535) continue;
                String host = octets[0] + "." + octets[1] + "." + octets[2] + "." + octets[3];
                endpoints.add(new Endpoint(i, matcher.start(), matcher.end(), host, port, octets));
            }
        }
        return endpoints;
    }

    /**
     * Digit strings that merely restate the endpoint: the port zero-padded
     * to six digits, and any 6-digit composition of consecutive IP octets
     * (as shown, or zero-padded pairs such as 192168 / 001042).
     */
    private static void addEndpointExclusions(Set<String> excluded, Endpoint endpoint) {
        excluded.add(padLeft(Integer.toString(endpoint.port), 6));
        for (int i = 0; i < 4; i++) {
            StringBuilder concat = new StringBuilder();
            for (int j = i; j < 4; j++) {
                concat.append(endpoint.octets[j]);
                if (concat.length() == 6) excluded.add(concat.toString());
            }
            if (i < 3) {
                excluded.add(padLeft(Integer.toString(endpoint.octets[i]), 3)
                        + padLeft(Integer.toString(endpoint.octets[i + 1]), 3));
            }
        }
        String hostDigits = endpoint.host.replace(".", "");
        if (hostDigits.length() == 6) excluded.add(hostDigits);
    }

    /**
     * Masks valid clock spans (hour <= 23, minute/second <= 59) and excludes
     * their 6-digit form, so a status-bar clock can neither be picked as
     * the code nor make the real code look ambiguous. A bare 6-digit code
     * that merely could be a time is unaffected unless that exact time is
     * also shown formatted on screen.
     */
    private static String maskTimes(String text, Set<String> excluded) {
        Matcher matcher = TIME_LIKE.matcher(text);
        StringBuilder out = null;
        int copied = 0;
        while (matcher.find()) {
            int hour = Integer.parseInt(matcher.group(1));
            int minute = Integer.parseInt(matcher.group(2));
            int second = matcher.group(3) == null ? -1 : Integer.parseInt(matcher.group(3));
            if (hour > 23 || minute > 59 || second > 59) continue;
            if (second >= 0) {
                excluded.add(padLeft(Integer.toString(hour), 2)
                        + padLeft(Integer.toString(minute), 2)
                        + padLeft(Integer.toString(second), 2));
                String asShown = matcher.group().replace(":", "");
                if (asShown.length() == 6) excluded.add(asShown);
            }
            if (out == null) out = new StringBuilder(text.length());
            out.append(text, copied, matcher.start());
            for (int i = matcher.start(); i < matcher.end(); i++) out.append(' ');
            copied = matcher.end();
        }
        if (out == null) return text;
        out.append(text, copied, text.length());
        return out.toString();
    }

    private static String maskSpan(String text, int start, int end) {
        StringBuilder out = new StringBuilder(text);
        for (int i = start; i < end && i < out.length(); i++) out.setCharAt(i, ' ');
        return out.toString();
    }

    private static String padLeft(String value, int length) {
        if (value.length() >= length) return value;
        StringBuilder out = new StringBuilder(length);
        for (int i = value.length(); i < length; i++) out.append('0');
        return out.append(value).toString();
    }
}
