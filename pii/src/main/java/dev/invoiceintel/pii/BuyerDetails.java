package dev.invoiceintel.pii;

import dev.invoiceintel.pii.internal.IndianStates;
import dev.invoiceintel.pii.internal.Labels;
import dev.invoiceintel.pii.internal.PageLayout;
import dev.invoiceintel.text.TextLayer;
import dev.invoiceintel.text.TextPage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The name, street parts, phone numbers and email addresses printed under the document's buyer
 * headings, to recognise the buyer in text that looks like seller data (ADR-39). City, state and
 * PIN are left out, because the seller can share them, and so are short parts such as "8th Floor".
 * Text is compared as in {@link LeakChecker}. It holds PII, so {@link #toString()} shows nothing.
 */
final class BuyerDetails {

  /** A numbered part of an address line needs this many words to identify the buyer. */
  private static final int MIN_PART_WORDS = 3;

  /** The same for a part without a number, such as a building or a locality. */
  private static final int MIN_PLACE_WORDS = 2;

  /** This many shared words of a name are the same name, whatever stands around them. */
  private static final int MIN_NAME_WORDS = 2;

  /** Digits of a phone number without its country code or leading zero. */
  private static final int PHONE_DIGITS = 10;

  private static final Pattern STATE =
      Pattern.compile("(?i)\\b(?:" + IndianStates.alternation() + ")\\b");

  /**
   * Digits that only spaces or punctuation separate: a phone number, perhaps with others. The
   * possessive quantifiers make it loop instead of recursing once per digit, so a long line can't
   * overflow the stack.
   */
  private static final Pattern DIGITS = Pattern.compile("\\d(?:[\\s()./-]{0,3}+\\d)*+");

  private static final Pattern DIGIT_GROUP = Pattern.compile("\\d+");

  private static final Pattern NOT_EMAIL = Pattern.compile("[\\s:,;<>]+");

  /** As in {@link RegexDetector}, but it can't start inside a word, which keeps it linear. */
  private static final Pattern EMAIL =
      Pattern.compile("(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]++@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

  /** "Email-" can also be the start of an address, so both readings are kept. */
  private static final Pattern EMAIL_LABEL =
      Pattern.compile("(?i)^(?:email|e[-_.]mail|mail)[-_.](?:id[-_.])?");

  /** The street can follow the name on the same line, after a comma or its first number. */
  private static final Pattern NAME_END = Pattern.compile("[,\\d]");

  private static final Pattern MESSRS = Pattern.compile("(?i)^\\W*+m/s\\b");

  /** What follows an ID label, unless the "label" is the start of a name. */
  private static final Pattern ID_VALUE =
      Pattern.compile("(?i)[\\d:]|^\\W*+(?:(?:no|number)\\W*+)?$");

  /** Longer runs of digits hold no real number; only their start and end are looked at. */
  private static final int MAX_RUN = 64;

  private static final Pattern FLOOR = Pattern.compile("(?i)\\s*\\w+\\s+floor\\s*");

  /** Words before or after a name that aren't part of it, in {@link LeakChecker#canonical} form. */
  private static final Set<String> NOT_NAMES =
      Set.of(
          "mr",
          "mrs",
          "ms",
          "miss",
          "dr",
          "shri",
          "smt",
          "name",
          "private",
          "pvt",
          "limited",
          "ltd",
          "llp",
          "company",
          "and",
          "the",
          "of",
          "customer",
          "buyer",
          "consignee",
          "recipient",
          "attn",
          "attention",
          "kind",
          "to");

  /** Words that show a line holds contact details or an address, not a name. */
  private static final Set<String> NAMELESS =
      Set.of(
          "phone",
          "mobile",
          "mob",
          "ph",
          "tel",
          "telephone",
          "contact",
          "email",
          "mail",
          "address",
          "flat",
          "house",
          "plot",
          "floor",
          "room",
          "door",
          "unit",
          "building",
          "tower",
          "block",
          "shop",
          "near",
          "opp",
          "opposite",
          "road",
          "street",
          "lane",
          "nagar",
          "colony",
          "sector",
          "apartment",
          "apartments",
          "residency",
          "society",
          "wing",
          "phase",
          "layout",
          "enclave",
          "complex",
          "heights",
          "bhavan",
          "bhawan",
          "marg",
          "chowk",
          "behind",
          "landmark",
          "village",
          "taluka",
          "district",
          "gst",
          "gstin");

  private final Set<String> values;
  private final Set<String> places;
  private final Set<Set<String>> names;
  private final Set<String> initials;
  private final boolean known;

  private BuyerDetails(
      Set<String> values,
      Set<String> places,
      Set<Set<String>> names,
      Set<String> initials,
      boolean known) {
    this.values = Set.copyOf(values);
    this.places = Set.copyOf(places);
    this.names = Set.copyOf(names);
    this.initials = Set.copyOf(initials);
    this.known = known;
  }

  /**
   * @param stops labels that end a buyer block
   */
  static BuyerDetails of(TextLayer layer, List<String> stops) {
    var values = new HashSet<String>();
    var places = new HashSet<String>();
    var names = new HashSet<Set<String>>();
    var initials = new HashSet<String>();
    boolean known = false;
    boolean nameless = false;
    for (TextPage page : layer.pages()) {
      PageLayout layout = PageLayout.of(page);
      for (PageLayout.Block block :
          layout.blocks(
              Labels.BUYER_ANCHORS, stops, List.of(), PageLayout.Alignment.LEFT_OR_RIGHT)) {
        List<String> lines = block.lines().stream().map(layout::text).toList();
        if (lines.isEmpty()) {
          continue;
        }
        lines.forEach(line -> addLine(line, values));
        boolean sure = addNames(lines, values, names, initials, places);
        known |= sure;
        nameless |= !sure;
      }
    }
    values.removeIf(PiiWords::isTooShort);
    return new BuyerDetails(values, places, names, initials, known && !nameless);
  }

  /**
   * Adds the name and places of one buyer block. Lines that only label something are passed over.
   *
   * @return whether the block surely shows a name
   */
  private static boolean addNames(
      List<String> lines,
      Set<String> values,
      Set<Set<String>> names,
      Set<String> initials,
      Set<String> places) {
    boolean sure = true;
    int at = 0;
    for (; at < lines.size() - 1; at++) {
      String line = lines.get(at);
      if (isNameLabel(line)) {
        continue;
      }
      // Below any other label something else than a name can stand, so it is only matched.
      if (!isIdLine(line) && !isLabel(line)) {
        break;
      }
      sure = false;
      if (!isIdLine(line)) {
        addName(line, values, names, initials);
      }
    }
    String line = lines.get(at);
    if (isIdLine(line)) {
      return false;
    }
    sure &= addName(line, values, names, initials) && !isLabel(line);
    String[] first = line.split(",", 2);
    var address = new ArrayList<String>(lines.subList(at + 1, lines.size()));
    if (first.length > 1) {
      address.addFirst(first[1]);
    }
    addPlaces(address, places);
    return sure;
  }

  private static boolean isNameLabel(String line) {
    return NOT_NAMES.containsAll(List.of(canonicalName(line).split(" ")));
  }

  private static boolean isLabel(String line) {
    return line.strip().endsWith(":");
  }

  /** Whether the line is a tax ID or its label; "Pan" can also start a name. */
  private static boolean isIdLine(String line) {
    int end = Labels.prefixEnd(line, Labels.SELLER_ID_LABELS);
    return end >= 0 && ID_VALUE.matcher(line.substring(end).split(",", 2)[0]).find();
  }

  /** In {@link LeakChecker#canonical} form, without a leading "M/s". */
  private static String canonicalName(String text) {
    return LeakChecker.canonical(MESSRS.matcher(text).replaceFirst(""));
  }

  /** The letters of a name made of initials only ("R K", "R.K.", "RK"), else empty. */
  private static String initialsOf(String text) {
    List<String> words =
        Stream.of(canonicalName(NAME_END.split(text, 2)[0]).split(" "))
            .filter(word -> !NOT_NAMES.contains(word))
            .toList();
    boolean initials =
        words.size() == 1
            ? words.getFirst().length() == 2
            : words.stream().allMatch(word -> word.length() == 1);
    return initials ? String.join("", words) : "";
  }

  /**
   * Adds the name {@code line} starts with, if any.
   *
   * @return whether it is surely a name; words before an address or contact word may not be
   */
  private static boolean addName(
      String line, Set<String> values, Set<Set<String>> names, Set<String> initials) {
    String name = NAME_END.split(line, 2)[0];
    // canonical() splits words of some scripts into single letters.
    boolean otherScript =
        !PiiWords.isTooShort(name)
            && name.codePoints().anyMatch(c -> c > 127 && Character.isLetter(c));
    boolean sure = true;
    var words = new LinkedHashSet<String>();
    for (String word : canonicalName(name).split(" ")) {
      if (NAMELESS.contains(word)) {
        sure = false;
        break;
      }
      if (word.length() > 1 && !NOT_NAMES.contains(word)) {
        words.add(word);
      }
    }
    if (!words.isEmpty()) {
      values.add(String.join(" ", words));
      names.add(Set.copyOf(words));
    }
    if (!otherScript) {
      String letters = initialsOf(line);
      if (!letters.isEmpty()) {
        // Too short to look for inside other text, so it can't rule out a weak block.
        initials.add(letters);
        return false;
      }
      if (words.isEmpty()) {
        return false;
      }
    }
    // As printed too: initials and words that canonical() splits up count only there.
    values.add(name);
    return sure;
  }

  private static void addLine(String line, Set<String> values) {
    if (isStreet(line)) {
      values.add(line);
    }
    for (String part : line.split(",")) {
      if (isStreet(part) && PiiWords.count(part) >= MIN_PART_WORDS) {
        values.add(part);
      }
    }
    values.addAll(phones(line));
    values.addAll(emails(line));
  }

  /** Parts without a number, except the state and what follows it, and the city before it. */
  private static void addPlaces(List<String> lines, Set<String> places) {
    var parts = new ArrayList<String>();
    for (String line : lines) {
      parts.addAll(List.of(line.split(",")));
    }
    int end = parts.size();
    for (int i = 0; i < parts.size(); i++) {
      if (STATE.matcher(parts.get(i)).find()) {
        // "Pune Maharashtra 411001" holds the city itself.
        end =
            PiiWords.count(STATE.matcher(parts.get(i)).replaceAll("").replaceAll("\\d", "")) > 0
                ? i
                : i - 1;
      }
    }
    for (int i = 0; i < end; i++) {
      String part = parts.get(i);
      if (part.chars().noneMatch(Character::isDigit)
          && PiiWords.count(part) >= MIN_PLACE_WORDS
          && !FLOOR.matcher(part).matches()) {
        places.add(part);
      }
    }
  }

  /** Every phone number {@code text} could hold; where one starts is unclear, each candidate. */
  private static Set<String> phones(String text) {
    var phones = new HashSet<String>();
    Matcher run = DIGITS.matcher(text);
    while (run.find()) {
      String digits = LeakChecker.Haystack.digitsOf(run.group());
      addPhone(digits, digits.length() - PHONE_DIGITS, phones);
      Matcher group = DIGIT_GROUP.matcher(run.group());
      int start = 0;
      while (start < MAX_RUN && group.find()) {
        addPhone(digits, start, phones);
        addPhone(digits, start + 1, phones); // after a leading zero
        addPhone(digits, start + 2, phones); // after the country code
        start += group.group().length();
      }
    }
    return phones;
  }

  private static List<String> emails(String text) {
    // Whole words too: they cover addresses with letters outside a-z.
    Stream<String> words =
        NOT_EMAIL
            .splitAsStream(text)
            .filter(word -> word.indexOf('@') > 0 && word.indexOf('@') < word.length() - 1)
            .filter(Labels::hasAlnum);
    Stream<String> addresses =
        EMAIL
            .matcher(text)
            .results()
            .map(MatchResult::group)
            .flatMap(email -> Stream.of(email, EMAIL_LABEL.matcher(email).replaceFirst("")));
    return Stream.concat(words, addresses).distinct().toList();
  }

  private static void addPhone(String digits, int start, Set<String> phones) {
    if (start >= 0 && start + PHONE_DIGITS <= digits.length()) {
      phones.add(digits.substring(start, start + PHONE_DIGITS));
    }
  }

  private static boolean isStreet(String text) {
    return text.chars().anyMatch(Character::isDigit)
        && text.chars().anyMatch(Character::isLetter)
        && !STATE.matcher(text).find();
  }

  /** Whether {@code text} holds a phone number or an email address, anyone's. */
  static boolean hasContact(String text) {
    return !phones(text).isEmpty() || !emails(text).isEmpty();
  }

  /**
   * Whether a buyer block shows no sure name, or there is none, so nothing can be ruled out as the
   * buyer's.
   */
  boolean isUnknown() {
    return !known;
  }

  /** Whether {@code text} holds the buyer's name, phone, email or a numbered part of the street. */
  boolean in(String text) {
    LeakChecker.Haystack haystack = LeakChecker.Haystack.of(text);
    return values.stream().anyMatch(haystack::contains)
        || hasName(haystack, MIN_NAME_WORDS)
        || initials.contains(initialsOf(text));
  }

  /**
   * As {@link #in}, or one word of the name, a building or a locality, which a seller could share.
   */
  boolean mayBeIn(String text) {
    LeakChecker.Haystack haystack = LeakChecker.Haystack.of(text);
    return in(text) || hasName(haystack, 1) || places.stream().anyMatch(haystack::contains);
  }

  private boolean hasName(LeakChecker.Haystack haystack, int minWords) {
    return names.stream()
        .anyMatch(name -> name.stream().filter(haystack::contains).count() >= minWords);
  }

  @Override
  public String toString() {
    return "BuyerDetails";
  }
}
