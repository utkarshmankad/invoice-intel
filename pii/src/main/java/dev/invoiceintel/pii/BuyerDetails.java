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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

  /** Longer runs of digits hold no real number; only their start and end are looked at. */
  private static final int MAX_RUN = 64;

  private static final Pattern FLOOR = Pattern.compile("(?i)\\s*\\w+\\s+floor\\s*");

  /** Words before or after a name that aren't part of it, in {@link LeakChecker#canonical} form. */
  private static final Set<String> NOT_NAMES =
      Set.of(
          "mr", "mrs", "ms", "miss", "dr", "shri", "smt", "name", "private", "pvt", "limited",
          "ltd", "llp", "company", "and", "the", "of");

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
          "society");

  private final Set<String> values;
  private final Set<String> places;
  private final Set<Set<String>> names;
  private final boolean known;

  private BuyerDetails(
      Set<String> values, Set<String> places, Set<Set<String>> names, boolean known) {
    this.values = Set.copyOf(values);
    this.places = Set.copyOf(places);
    this.names = Set.copyOf(names);
    this.known = known;
  }

  /**
   * @param stops labels that end a buyer block
   */
  static BuyerDetails of(TextLayer layer, List<String> stops) {
    var values = new HashSet<String>();
    var places = new HashSet<String>();
    var names = new HashSet<Set<String>>();
    boolean known = false;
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
        // "Name:" can have a line of its own.
        int at = 0;
        while (at < lines.size() - 1 && isNameLabel(lines.get(at))) {
          at++;
        }
        known |= addName(lines.get(at), values, names);
        String[] first = lines.get(at).split(",", 2);
        var address = new ArrayList<String>(lines.subList(at + 1, lines.size()));
        if (first.length > 1) {
          address.addFirst(first[1]);
        }
        addPlaces(address, places);
      }
    }
    values.removeIf(PiiWords::isTooShort);
    return new BuyerDetails(values, places, names, known);
  }

  private static boolean isNameLabel(String line) {
    return NOT_NAMES.containsAll(List.of(LeakChecker.canonical(line).split(" ")));
  }

  /**
   * Adds the name {@code line} starts with, if any.
   *
   * @return whether it is surely a name; words before an address or contact word may not be
   */
  private static boolean addName(String line, Set<String> values, Set<Set<String>> names) {
    // The street can follow the name on the same line, after a comma or its first number.
    String name = line.split("[,\\d]", 2)[0];
    // canonical() splits words of some scripts into single letters.
    boolean otherScript =
        !PiiWords.isTooShort(name)
            && name.codePoints().anyMatch(c -> c > 127 && Character.isLetter(c));
    boolean sure = true;
    var words = new LinkedHashSet<String>();
    for (String word : LeakChecker.canonical(name).split(" ")) {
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
    if (words.isEmpty() && !otherScript) {
      return false;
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
    return NOT_EMAIL
        .splitAsStream(text)
        .filter(word -> word.indexOf('@') > 0 && word.indexOf('@') < word.length() - 1)
        .filter(Labels::hasAlnum)
        .toList();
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

  /** Whether no sure buyer name was found, so nothing can be ruled out as the buyer's. */
  boolean isUnknown() {
    return !known;
  }

  /** Whether {@code text} holds the buyer's name, phone, email or a numbered part of the street. */
  boolean in(String text) {
    LeakChecker.Haystack haystack = LeakChecker.Haystack.of(text);
    return values.stream().anyMatch(haystack::contains) || hasName(haystack);
  }

  /** As {@link #in}, or a building or locality of the buyer, which a seller could share. */
  boolean mayBeIn(String text) {
    LeakChecker.Haystack haystack = LeakChecker.Haystack.of(text);
    return in(text) || places.stream().anyMatch(haystack::contains);
  }

  private boolean hasName(LeakChecker.Haystack haystack) {
    return names.stream()
        .anyMatch(name -> name.stream().filter(haystack::contains).count() >= MIN_NAME_WORDS);
  }

  @Override
  public String toString() {
    return "BuyerDetails";
  }
}
