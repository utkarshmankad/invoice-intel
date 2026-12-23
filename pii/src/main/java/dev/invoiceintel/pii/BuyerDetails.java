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

  private static final Pattern PHONE = Pattern.compile("\\d(?:[\\s()./-]{0,3}\\d){9,12}");

  private static final Pattern EMAIL = Pattern.compile("[^\\s:,;<>]+@[^\\s:,;<>]+");

  private static final Pattern FLOOR = Pattern.compile("(?i)\\s*\\w+\\s+floor\\s*");

  /** Words before or after a name that aren't part of it, in {@link LeakChecker#canonical} form. */
  private static final Set<String> NOT_NAMES =
      Set.of(
          "mr", "mrs", "ms", "miss", "dr", "shri", "smt", "name", "private", "pvt", "limited",
          "ltd", "llp", "company", "and", "the", "of");

  private final Set<String> values;
  private final Set<String> places;
  private final Set<Set<String>> names;

  private BuyerDetails(Set<String> values, Set<String> places, Set<Set<String>> names) {
    this.values = Set.copyOf(values);
    this.places = Set.copyOf(places);
    this.names = Set.copyOf(names);
  }

  /**
   * @param stops labels that end a buyer block
   */
  static BuyerDetails of(TextLayer layer, List<String> stops) {
    var values = new HashSet<String>();
    var places = new HashSet<String>();
    var names = new HashSet<Set<String>>();
    for (TextPage page : layer.pages()) {
      PageLayout layout = PageLayout.of(page);
      for (PageLayout.Block block :
          layout.blocks(
              Labels.BUYER_ANCHORS, stops, List.of(), PageLayout.Alignment.LEFT_OR_RIGHT)) {
        List<String> lines = block.lines().stream().map(layout::text).toList();
        if (lines.isEmpty()) {
          continue;
        }
        addName(lines.getFirst(), values, names);
        lines.forEach(line -> addLine(line, values));
        addPlaces(lines.subList(1, lines.size()), places);
      }
    }
    values.removeIf(PiiWords::isTooShort);
    return new BuyerDetails(values, places, names);
  }

  private static void addName(String line, Set<String> values, Set<Set<String>> names) {
    // The street can follow the name on the same line, after a comma or its first number.
    String name = line.split("[,\\d]", 2)[0];
    var words = new LinkedHashSet<String>();
    for (String word : LeakChecker.canonical(name).split(" ")) {
      if (word.length() > 1 && !NOT_NAMES.contains(word)) {
        words.add(word);
      }
    }
    if (!words.isEmpty()) {
      values.add(String.join(" ", words));
    }
    if (words.size() >= MIN_NAME_WORDS) {
      names.add(Set.copyOf(words));
    }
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
    phones(line).forEach(values::add);
    Matcher email = EMAIL.matcher(line);
    while (email.find()) {
      values.add(email.group());
    }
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

  private static List<String> phones(String text) {
    var phones = new ArrayList<String>();
    Matcher phone = PHONE.matcher(text);
    while (phone.find()) {
      String digits = LeakChecker.Haystack.digitsOf(phone.group());
      phones.add(digits.substring(digits.length() - PHONE_DIGITS));
    }
    return phones;
  }

  private static boolean isStreet(String text) {
    return text.chars().anyMatch(Character::isDigit)
        && text.chars().anyMatch(Character::isLetter)
        && !STATE.matcher(text).find();
  }

  /** Whether {@code text} holds a phone number or an email address, anyone's. */
  static boolean hasContact(String text) {
    return PHONE.matcher(text).find() || EMAIL.matcher(text).find();
  }

  /** Whether no buyer details were found, so nothing can be ruled out as the buyer's. */
  boolean isEmpty() {
    return values.isEmpty();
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
