import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * Owner-run data preparation for plan tasks D2–D4 and D6. Runs on the owner's machine only: it
 * reads the Amazon.in export, picks a varied invoice set and copies it into the git-ignored data
 * folders. With {@code --all} (D6) it adds every invoice in the given folders that isn't in
 * {@code data/raw/} yet, keeping the existing files and their numbers (D5 labels refer to them).
 *
 * <p>PII rule (.claude/rules/pii.md): the console output is aggregate counts, years and CSV column
 * names only. It never prints file names, paths, text or values, so it is safe to share. The only
 * file that maps copies back to sources is {@code data/raw/_selection.csv}, which stays private.
 *
 * <p>Usage: {@code scripts/data/select-invoices.sh <export-dir>... [--count 20] [--scans 5] [--all]
 * [--apply] [--force]}. Without {@code --apply} it only reports what it would do.
 */
public final class SelectInvoices {

  private static final LocalDate GST_START = LocalDate.of(2017, 7, 1);
  private static final int FIRST_YEAR = 2013;
  private static final int LAST_YEAR = 2026;

  // D3 quotas (plan.md): ≥2 credit notes, ≥3 pre-GST, Amazon Retail and third-party sellers.
  private static final int MIN_CREDIT_NOTES = 2;
  private static final int MIN_PRE_GST = 3;
  private static final int MIN_RETAIL = 3;
  // Third-party sellers bring other seller states and GSTINs; most orders are Amazon Retail.
  private static final int MIN_THIRD_PARTY = 5;
  private static final int MIN_PER_TAX = 3;
  private static final int MIN_MULTI_PAGE = 2;

  // Amazon's own retail entities on Amazon.in invoices; every other seller is third-party.
  private static final Pattern RETAIL_SELLER =
      Pattern.compile(
          "cloudtail|appario|amazon retail|clicktech|amazon wholesale|amazon seller services",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern CREDIT_NOTE =
      Pattern.compile("credit\\s+note", Pattern.CASE_INSENSITIVE);
  private static final Pattern IGST = Pattern.compile("\\bIGST\\b");
  private static final Pattern CGST = Pattern.compile("\\bCGST\\b");
  private static final Pattern GST_WORD = Pattern.compile("\\bGST(IN)?\\b");
  private static final Pattern VAT_OR_CST = Pattern.compile("\\b(VAT|CST|TIN)\\b");
  private static final String DATE = "(\\d{1,2})\\s*[./-]\\s*(\\d{1,2})\\s*[./-]\\s*(\\d{4})";
  private static final Pattern INVOICE_DATE =
      Pattern.compile("invoice\\s*date\\s*[:\\-]?\\s*" + DATE, Pattern.CASE_INSENSITIVE);
  private static final Pattern ORDER_DATE =
      Pattern.compile("order\\s*date\\s*[:\\-]?\\s*" + DATE, Pattern.CASE_INSENSITIVE);
  private static final Pattern ANY_DATE = Pattern.compile("\\b" + DATE + "\\b");
  // "12 Mar 2021", "12-March-2021", "Mar 12, 2021".
  private static final Pattern DAY_MONTH_YEAR =
      Pattern.compile("\\b(\\d{1,2})[ -]([A-Za-z]{3,9})[ ,-]+(\\d{4})\\b");
  private static final Pattern MONTH_DAY_YEAR =
      Pattern.compile("\\b([A-Za-z]{3,9}) (\\d{1,2}),? (\\d{4})\\b");
  private static final List<String> MONTHS =
      List.of("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec");
  // ISO yyyy-mm-dd, as in some exports and the synthetic fixtures.
  private static final Pattern ISO_DATE = Pattern.compile("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b");

  // Column → order_history_item field (architecture.md §7); unknown columns map to null.
  private static final Map<String, String> KNOWN_COLUMNS =
      Map.of(
          "order id", "order_token",
          "order date", "order_date",
          "product name", "product_name",
          "asin", "asin",
          "quantity", "quantity",
          "original quantity", "quantity",
          "unit price", "unit_price",
          "total owed", "item_total",
          "total amount", "item_total",
          "transaction amount", "item_total");

  enum Kind {
    GST_INVOICE,
    CREDIT_NOTE,
    PRE_GST
  }

  enum Seller {
    AMAZON_RETAIL,
    THIRD_PARTY,
    UNKNOWN
  }

  enum Tax {
    IGST,
    CGST_SGST,
    NONE
  }

  record Invoice(
      Path source,
      String sha256,
      String extension,
      int pages,
      boolean hasText,
      Integer year,
      Kind kind,
      Seller seller,
      Tax tax) {

    boolean multiPage() {
      return pages > 1;
    }
  }

  public static void main(String[] args) throws IOException {
    var options = Options.parse(args);
    Path repo = Path.of("").toAbsolutePath();
    if (!Files.isDirectory(repo.resolve("data/raw"))) {
      fail("run from the repository root (data/raw not found)");
    }
    var files = new ArrayList<Path>();
    for (Path export : options.exports) {
      if (!Files.isDirectory(export)) {
        fail("export directory not found");
      }
      try (Stream<Path> walk = Files.walk(export)) {
        files.addAll(walk.filter(Files::isRegularFile).sorted().toList());
      }
    }

    var errors = new TreeMap<String, Integer>();
    var csvs = new ArrayList<Path>();
    var invoices = new ArrayList<Invoice>();
    var seen = new HashSet<String>();
    int duplicates = 0;
    for (Path file : files) {
      String ext = extension(file);
      try {
        if (ext.equals("csv")) {
          csvs.add(file);
          continue;
        }
        if (!Set.of("pdf", "jpg", "jpeg", "png").contains(ext)) {
          continue;
        }
        String hash = sha256(file);
        if (!seen.add(hash)) {
          duplicates++;
          continue;
        }
        invoices.add(ext.equals("pdf") ? analysePdf(file, hash) : image(file, ext, hash));
      } catch (IOException | RuntimeException e) {
        // Class name only: messages of PDF and IO errors can contain paths.
        errors.merge(e.getClass().getSimpleName(), 1, Integer::sum);
      }
    }

    System.out.println("== Export scan (counts only)");
    System.out.printf("files: %d, CSV: %d, invoice candidates: %d, duplicate bytes skipped: %d%n",
        files.size(), csvs.size(), invoices.size(), duplicates);
    if (!errors.isEmpty()) {
      System.out.println("unreadable files by error type: " + errors);
    }
    describe("corpus", invoices);

    // --all leaves the order history alone: its mapping may already be reviewed (D2).
    long retailOrders = orderHistory(repo, csvs, options.apply && !options.all);

    if (options.all) {
      addAll(repo, invoices, retailOrders, options.apply);
      return;
    }
    var digital = invoices.stream().filter(i -> i.extension.equals("pdf") && i.hasText).toList();
    var selected = selectRich(digital, options.count);
    describe("D3 selection", selected);
    reportD3Gaps(selected, options.count);

    var scans =
        invoices.stream().filter(i -> !i.hasText).sorted(byYear()).limit(options.scans).toList();
    System.out.printf("%n== D4: scans/photos in the export: %d, selected: %d%n",
        invoices.stream().filter(i -> !i.hasText).count(), scans.size());
    if (scans.size() < 3) {
      System.out.printf(
          "D4 needs 3–5: photograph or print-and-scan %d more invoices yourself and drop them in"
              + " data/raw/ as scan-NNN.jpg/png.%n",
          3 - scans.size());
    }

    if (!options.apply) {
      System.out.println("\nDry run: nothing copied. Re-run with --apply to copy.");
      return;
    }
    copy(repo, selected, scans, options.force);
  }

  // ---------------------------------------------------------------------------------------------
  // D2: order history

  /** Export file kinds: physical orders (with shipments) are what invoices reconcile against. */
  enum OrderFileKind {
    RETAIL,
    DIGITAL,
    OTHER
  }

  record OrderFile(Path source, List<String> columns, OrderFileKind kind) {}

  /** Reports the order-history CSVs, copies them if {@code copy}; returns distinct RETAIL orders. */
  private static long orderHistory(Path repo, List<Path> csvs, boolean copy) throws IOException {
    var orderFiles = new ArrayList<OrderFile>();
    for (Path csv : csvs) {
      List<String> header = header(csv);
      var lower = header.stream().map(h -> h.toLowerCase(Locale.ROOT)).toList();
      if (lower.contains("order id") && lower.contains("order date")) {
        OrderFileKind kind =
            lower.contains("digital order item id")
                ? OrderFileKind.DIGITAL
                : lower.stream().anyMatch(h -> h.startsWith("shipment") || h.startsWith("carrier"))
                    ? OrderFileKind.RETAIL
                    : OrderFileKind.OTHER;
        orderFiles.add(new OrderFile(csv, header, kind));
      }
    }
    orderFiles.sort(Comparator.comparing(OrderFile::kind));
    System.out.printf("%n== D2: order-history CSV files found: %d%n", orderFiles.size());
    if (orderFiles.isEmpty()) {
      System.out.println(
          "No CSV with 'Order ID' and 'Order Date' columns. The order history comes from the"
              + " 'Request Your Data' export (Retail.OrderHistory.*.csv), not from invoice downloads.");
      return -1;
    }
    // Column names are not PII (they are Amazon's export schema), so they may be printed.
    for (int i = 0; i < orderFiles.size(); i++) {
      var file = orderFiles.get(i);
      System.out.printf(
          "  order-history-%d.csv: kind=%s, rows=%d, columns=%d%n",
          i + 1, file.kind, rows(file.source), file.columns.size());
      for (String column : file.columns) {
        String target = KNOWN_COLUMNS.get(column.toLowerCase(Locale.ROOT));
        System.out.println("    " + column + (target == null ? "" : "  -> " + target));
      }
    }
    var retailOrderIds = new HashSet<String>();
    for (var file : orderFiles) {
      if (file.kind == OrderFileKind.RETAIL) {
        retailOrderIds.addAll(columnValues(file.source, "order id"));
      }
    }
    System.out.printf("distinct RETAIL orders: %d%n", retailOrderIds.size());
    if (!copy) {
      return retailOrderIds.size();
    }
    Path target = repo.resolve("data/order-history");
    for (int i = 0; i < orderFiles.size(); i++) {
      Files.copy(
          orderFiles.get(i).source,
          target.resolve("order-history-%d.csv".formatted(i + 1)),
          StandardCopyOption.REPLACE_EXISTING);
    }
    writeMapping(repo.resolve("config/order-history-mapping.yml"), orderFiles);
    System.out.println("Copied to data/order-history/ and wrote config/order-history-mapping.yml");
    return retailOrderIds.size();
  }

  private static void writeMapping(Path file, List<OrderFile> orderFiles) throws IOException {
    Files.createDirectories(file.getParent());
    var yml = new StringBuilder();
    yml.append("# Columns of the Amazon.in order-history export (plan D2, REC-1). Column names\n")
        .append("# only, never values. `target` is the order_history_item field\n")
        .append("# (architecture.md §7), or null when the column isn't imported. Names are\n")
        .append("# kept exactly as in the CSV header, including HTML entities such as &amp;.\n")
        .append("# RETAIL files hold physical orders, which invoices reconcile against;\n")
        .append("# DIGITAL files (recharges, e-books) mostly have no GST invoice.\n")
        .append("# Generated by scripts/data/select-invoices.sh; review the targets.\n")
        .append("files:\n");
    for (int i = 0; i < orderFiles.size(); i++) {
      var orderFile = orderFiles.get(i);
      yml.append("  - file: order-history-")
          .append(i + 1)
          .append(".csv\n    kind: ")
          .append(orderFile.kind)
          .append("\n    columns:\n");
      for (String column : orderFile.columns) {
        String target = KNOWN_COLUMNS.get(column.toLowerCase(Locale.ROOT));
        yml.append("      - name: \"")
            .append(column.replace("\"", "\\\""))
            .append("\"\n        target: ")
            .append(target == null ? "null" : target)
            .append('\n');
      }
    }
    Files.writeString(file, yml, StandardCharsets.UTF_8);
  }

  private static long rows(Path csv) throws IOException {
    // Approximate (quoted multi-line cells count extra); a count, never content.
    try (Stream<String> lines = Files.lines(csv, StandardCharsets.UTF_8)) {
      return Math.max(0, lines.count() - 1);
    } catch (UncheckedIOException e) {
      return -1;
    }
  }

  private static List<String> header(Path csv) throws IOException {
    try (var reader = Files.newBufferedReader(csv, StandardCharsets.UTF_8)) {
      String line = reader.readLine();
      if (line == null) {
        return List.of();
      }
      line = line.replace("﻿", "");
      var cells = new ArrayList<String>();
      var cell = new StringBuilder();
      boolean quoted = false;
      for (char c : line.toCharArray()) {
        if (c == '"') {
          quoted = !quoted;
        } else if (c == ',' && !quoted) {
          cells.add(cell.toString().trim());
          cell.setLength(0);
        } else {
          cell.append(c);
        }
      }
      cells.add(cell.toString().trim());
      return cells;
    }
  }

  /** Values of one column (case-insensitive header match); used for counts only, never printed. */
  private static List<String> columnValues(Path csv, String column) throws IOException {
    List<List<String>> records = records(Files.readString(csv, StandardCharsets.UTF_8));
    if (records.isEmpty()) {
      return List.of();
    }
    var lower = records.getFirst().stream().map(h -> h.strip().toLowerCase(Locale.ROOT)).toList();
    int index = lower.indexOf(column);
    if (index < 0) {
      return List.of();
    }
    return records.stream()
        .skip(1)
        .filter(r -> r.size() > index && !r.get(index).isBlank())
        .map(r -> r.get(index).strip())
        .toList();
  }

  /** RFC 4180 records: quoted cells may hold commas, doubled quotes and line breaks. */
  static List<List<String>> records(String text) {
    var records = new ArrayList<List<String>>();
    var record = new ArrayList<String>();
    var cell = new StringBuilder();
    boolean quoted = false;
    String body = text.replace("\uFEFF", "");
    for (int i = 0; i < body.length(); i++) {
      char c = body.charAt(i);
      if (quoted) {
        if (c == '"' && i + 1 < body.length() && body.charAt(i + 1) == '"') {
          cell.append('"');
          i++;
        } else if (c == '"') {
          quoted = false;
        } else {
          cell.append(c);
        }
      } else if (c == '"') {
        quoted = true;
      } else if (c == ',') {
        record.add(cell.toString());
        cell.setLength(0);
      } else if (c == '\n' || c == '\r') {
        if (c == '\r' && i + 1 < body.length() && body.charAt(i + 1) == '\n') {
          i++;
        }
        record.add(cell.toString());
        cell.setLength(0);
        records.add(record);
        record = new ArrayList<>();
      } else {
        cell.append(c);
      }
    }
    if (!cell.isEmpty() || !record.isEmpty()) {
      record.add(cell.toString());
      records.add(record);
    }
    return records;
  }

  // ---------------------------------------------------------------------------------------------
  // Classification

  private static Invoice analysePdf(Path file, String hash) throws IOException {
    try (var pdf = Loader.loadPDF(file.toFile())) {
      int pages = pdf.getNumberOfPages();
      var stripper = new PDFTextStripper();
      stripper.setEndPage(Math.min(pages, 3));
      String text = stripper.getText(pdf);
      boolean hasText = text.strip().length() > 50;
      if (!hasText) {
        return new Invoice(file, hash, "pdf", pages, false, null, null, Seller.UNKNOWN, Tax.NONE);
      }
      Integer year = date(text).map(LocalDate::getYear).orElse(null);
      boolean preGstDate = date(text).map(d -> d.isBefore(GST_START)).orElse(false);
      boolean preGstText = !GST_WORD.matcher(text).find() && VAT_OR_CST.matcher(text).find();
      Kind kind =
          CREDIT_NOTE.matcher(text).find()
              ? Kind.CREDIT_NOTE
              : preGstDate || preGstText ? Kind.PRE_GST : Kind.GST_INVOICE;
      Seller seller =
          RETAIL_SELLER.matcher(text).find() ? Seller.AMAZON_RETAIL : Seller.THIRD_PARTY;
      Tax tax =
          IGST.matcher(text).find()
              ? Tax.IGST
              : CGST.matcher(text).find() ? Tax.CGST_SGST : Tax.NONE;
      return new Invoice(file, hash, "pdf", pages, true, year, kind, seller, tax);
    }
  }

  private static Invoice image(Path file, String ext, String hash) {
    return new Invoice(file, hash, ext.equals("jpeg") ? "jpg" : ext, 1, false, null, null,
        Seller.UNKNOWN, Tax.NONE);
  }

  private static Optional<LocalDate> date(String text) {
    for (Pattern p : List.of(INVOICE_DATE, ORDER_DATE, ANY_DATE, ISO_DATE)) {
      boolean iso = p == ISO_DATE;
      Matcher m = p.matcher(text);
      while (m.find()) {
        try {
          var d =
              LocalDate.of(
                  Integer.parseInt(m.group(iso ? 1 : 3)),
                  Integer.parseInt(m.group(2)),
                  Integer.parseInt(m.group(iso ? 3 : 1)));
          if (d.getYear() >= 2010 && d.getYear() <= LAST_YEAR) {
            return Optional.of(d);
          }
        } catch (DateTimeException ignored) {
          // Not a dd.mm.yyyy date; try the next match.
        }
      }
    }
    for (Pattern p : List.of(DAY_MONTH_YEAR, MONTH_DAY_YEAR)) {
      boolean dayFirst = p == DAY_MONTH_YEAR;
      Matcher m = p.matcher(text);
      while (m.find()) {
        String name = m.group(dayFirst ? 2 : 1).toLowerCase(Locale.ROOT);
        int month = MONTHS.indexOf(name.substring(0, 3)) + 1;
        if (month == 0) {
          continue;
        }
        try {
          var d =
              LocalDate.of(
                  Integer.parseInt(m.group(3)), month, Integer.parseInt(m.group(dayFirst ? 1 : 2)));
          if (d.getYear() >= 2010 && d.getYear() <= LAST_YEAR) {
            return Optional.of(d);
          }
        } catch (DateTimeException ignored) {
          // Day out of range for the month; try the next match.
        }
      }
    }
    return Optional.empty();
  }

  // ---------------------------------------------------------------------------------------------
  // D3: pick a varied set

  /**
   * Greedy cover: each pick is the candidate that fills the most unmet quotas (credit notes,
   * pre-GST, both seller types, both tax types, multi-page, one per year 2013–2026); ties go to the
   * least-covered year. Deterministic for the same export.
   */
  static List<Invoice> selectRich(List<Invoice> candidates, int count) {
    var pool = new ArrayList<>(candidates);
    pool.sort(Comparator.comparing((Invoice i) -> i.source.toString()));
    var chosen = new ArrayList<Invoice>();
    while (chosen.size() < count && !pool.isEmpty()) {
      Invoice best = null;
      int bestGain = -1;
      int bestYearCount = Integer.MAX_VALUE;
      for (Invoice candidate : pool) {
        int gain = gain(chosen, candidate);
        int yearCount = yearCount(chosen, candidate.year);
        if (gain > bestGain || (gain == bestGain && yearCount < bestYearCount)) {
          best = candidate;
          bestGain = gain;
          bestYearCount = yearCount;
        }
      }
      chosen.add(best);
      pool.remove(best);
    }
    chosen.sort(byYear());
    return chosen;
  }

  private static int gain(List<Invoice> chosen, Invoice c) {
    int gain = 0;
    if (c.kind == Kind.CREDIT_NOTE && count(chosen, i -> i.kind == Kind.CREDIT_NOTE) < MIN_CREDIT_NOTES) {
      gain += 10; // hard D3 requirement: beats any mix of soft gains
    }
    if (c.kind == Kind.PRE_GST && count(chosen, i -> i.kind == Kind.PRE_GST) < MIN_PRE_GST) {
      gain += 10;
    }
    int sellerQuota = c.seller == Seller.THIRD_PARTY ? MIN_THIRD_PARTY : MIN_RETAIL;
    if (c.seller != Seller.UNKNOWN && count(chosen, i -> i.seller == c.seller) < sellerQuota) {
      gain += 2;
    }
    if (c.tax != Tax.NONE && count(chosen, i -> i.tax == c.tax) < MIN_PER_TAX) {
      gain += 2;
    }
    if (c.multiPage() && count(chosen, Invoice::multiPage) < MIN_MULTI_PAGE) {
      gain += 1;
    }
    if (c.year != null && c.year >= FIRST_YEAR && yearCount(chosen, c.year) == 0) {
      gain += 2;
    }
    return gain;
  }

  private static int yearCount(List<Invoice> chosen, Integer year) {
    return year == null ? Integer.MAX_VALUE / 2 : count(chosen, i -> year.equals(i.year));
  }

  private static int count(List<Invoice> invoices, java.util.function.Predicate<Invoice> test) {
    return (int) invoices.stream().filter(test).count();
  }

  private static void reportD3Gaps(List<Invoice> selected, int count) {
    var gaps = new ArrayList<String>();
    if (selected.size() < count) {
      gaps.add("only %d of %d digital invoices available".formatted(selected.size(), count));
    }
    int credit = count(selected, i -> i.kind == Kind.CREDIT_NOTE);
    if (credit < MIN_CREDIT_NOTES) {
      gaps.add("credit notes %d/%d: download credit notes for returned orders".formatted(credit, MIN_CREDIT_NOTES));
    }
    int preGst = count(selected, i -> i.kind == Kind.PRE_GST);
    if (preGst < MIN_PRE_GST) {
      gaps.add("pre-GST %d/%d: download invoices for orders before July 2017".formatted(preGst, MIN_PRE_GST));
    }
    for (Seller s : List.of(Seller.AMAZON_RETAIL, Seller.THIRD_PARTY)) {
      if (count(selected, i -> i.seller == s) == 0) {
        gaps.add("no " + s + " seller");
      }
    }
    var missingYears = new ArrayList<Integer>();
    for (int y = FIRST_YEAR; y <= LAST_YEAR; y++) {
      int year = y;
      if (count(selected, i -> Integer.valueOf(year).equals(i.year)) == 0) {
        missingYears.add(y);
      }
    }
    if (!missingYears.isEmpty()) {
      gaps.add("years without an invoice: " + missingYears);
    }
    System.out.println(gaps.isEmpty() ? "D3 requirements met." : "D3 gaps:");
    gaps.forEach(g -> System.out.println("  - " + g));
  }

  // ---------------------------------------------------------------------------------------------
  // D6: add every invoice

  private static final Pattern CORPUS_FILE = Pattern.compile("(inv|scan)-(\\d+)\\.[a-z]+");

  /**
   * Adds every invoice from the export that isn't in data/raw yet (same bytes = same invoice).
   * Existing inv-/scan- files keep their names; new ones continue the numbering. Text PDFs become
   * inv-NNN, scans, photos and image-only PDFs scan-NNN.
   */
  private static void addAll(Path repo, List<Invoice> invoices, long retailOrders, boolean apply)
      throws IOException {
    Path raw = repo.resolve("data/raw");
    var have = new HashSet<String>();
    int lastInv = 0;
    int lastScan = 0;
    try (Stream<Path> existing = Files.list(raw)) {
      for (Path file : existing.toList()) {
        Matcher m = CORPUS_FILE.matcher(file.getFileName().toString());
        if (!m.matches()) {
          continue;
        }
        have.add(sha256(file));
        int n = Integer.parseInt(m.group(2));
        if (m.group(1).equals("inv")) {
          lastInv = Math.max(lastInv, n);
        } else {
          lastScan = Math.max(lastScan, n);
        }
      }
    }
    var fresh = invoices.stream().filter(i -> !have.contains(i.sha256)).sorted(byYear()).toList();
    var digital = fresh.stream().filter(i -> i.extension.equals("pdf") && i.hasText).toList();
    var scans = fresh.stream().filter(i -> !i.hasText).toList();

    System.out.printf("%n== D6: already in data/raw: %d, new in the export: %d%n", have.size(), fresh.size());
    describe("D6 additions", fresh);
    int corpus = have.size() + fresh.size();
    System.out.printf("%ncorpus after --apply: %d (D6 target 150–300)%n", corpus);
    if (retailOrders > corpus) {
      System.out.printf(
          "The order history has %d RETAIL orders but only %d invoices are here: download the"
              + " missing invoices into a folder and pass it as another <export-dir>.%n",
          retailOrders, corpus);
    }
    if (!apply) {
      System.out.println("\nDry run: nothing copied. Re-run with --apply to copy.");
      return;
    }
    var manifest = new StringBuilder();
    Path manifestFile = raw.resolve("_selection.csv");
    if (!Files.exists(manifestFile)) {
      manifest.append("file,source,kind,seller,tax,year,pages\n");
    }
    for (Invoice inv : digital) {
      manifest.append(copyOne(raw, inv, "inv-%03d.%s".formatted(++lastInv, inv.extension)));
    }
    for (Invoice inv : scans) {
      manifest.append(copyOne(raw, inv, "scan-%03d.%s".formatted(++lastScan, inv.extension)));
    }
    Files.writeString(manifestFile, manifest, StandardCharsets.UTF_8,
        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    System.out.printf("%nAdded %d invoices and %d scans to data/raw/ (manifest appended).%n",
        digital.size(), scans.size());
  }

  private static String copyOne(Path raw, Invoice inv, String name) throws IOException {
    // No REPLACE_EXISTING: never overwrite a file that may already be labelled (D5).
    Files.copy(inv.source, raw.resolve(name));
    return manifestRow(name, inv);
  }

  private static String manifestRow(String name, Invoice inv) {
    return String.join(",", name, "\"" + inv.source + "\"", String.valueOf(inv.kind),
        String.valueOf(inv.seller), String.valueOf(inv.tax), String.valueOf(inv.year),
        String.valueOf(inv.pages)) + "\n";
  }

  // ---------------------------------------------------------------------------------------------
  // Output

  private static void describe(String label, List<Invoice> invoices) {
    System.out.printf("%n== %s: %d%n", label, invoices.size());
    System.out.println("  by type:   " + histogram(invoices, i -> i.hasText ? i.extension + "-text" : i.extension + "-scan"));
    var digital = invoices.stream().filter(i -> i.hasText).toList();
    System.out.println("  by kind:   " + histogram(digital, i -> String.valueOf(i.kind)));
    System.out.println("  by seller: " + histogram(digital, i -> String.valueOf(i.seller)));
    System.out.println("  by tax:    " + histogram(digital, i -> String.valueOf(i.tax)));
    System.out.println("  by year:   " + histogram(digital, i -> i.year == null ? "unknown" : i.year.toString()));
    System.out.println("  multi-page: " + count(invoices, Invoice::multiPage));
  }

  private static Map<String, Integer> histogram(
      List<Invoice> invoices, java.util.function.Function<Invoice, String> key) {
    var map = new TreeMap<String, Integer>();
    invoices.forEach(i -> map.merge(key.apply(i), 1, Integer::sum));
    return map;
  }

  private static void copy(Path repo, List<Invoice> selected, List<Invoice> scans, boolean force)
      throws IOException {
    Path raw = repo.resolve("data/raw");
    try (Stream<Path> existing = Files.list(raw)) {
      boolean occupied =
          existing.map(p -> p.getFileName().toString()).anyMatch(n -> n.matches("(inv|scan)-\\d+\\..*"));
      if (occupied && !force) {
        fail("data/raw already has inv-/scan- files; re-run with --force to overwrite");
      }
    }
    var manifest = new StringBuilder("file,source,kind,seller,tax,year,pages\n");
    var names = new LinkedHashMap<Invoice, String>();
    for (int i = 0; i < selected.size(); i++) {
      names.put(selected.get(i), "inv-%03d.%s".formatted(i + 1, selected.get(i).extension));
    }
    for (int i = 0; i < scans.size(); i++) {
      names.put(scans.get(i), "scan-%03d.%s".formatted(i + 1, scans.get(i).extension));
    }
    for (var entry : names.entrySet()) {
      Invoice inv = entry.getKey();
      Files.copy(inv.source, raw.resolve(entry.getValue()), StandardCopyOption.REPLACE_EXISTING);
      manifest.append(manifestRow(entry.getValue(), inv));
    }
    // Private: maps the neutral names back to source paths. Never share or commit it.
    Files.writeString(raw.resolve("_selection.csv"), manifest, StandardCharsets.UTF_8);
    System.out.printf("%nCopied %d invoices and %d scans to data/raw/ (manifest: data/raw/_selection.csv, private).%n",
        selected.size(), scans.size());
  }

  // ---------------------------------------------------------------------------------------------

  private static Comparator<Invoice> byYear() {
    return Comparator.comparing((Invoice i) -> i.year == null ? 0 : i.year)
        .thenComparing(i -> i.source.toString());
  }

  private static String extension(Path file) {
    String name = file.getFileName().toString();
    int dot = name.lastIndexOf('.');
    return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
  }

  private static String sha256(Path file) throws IOException {
    try (InputStream in = Files.newInputStream(file)) {
      var digest = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[8192];
      for (int n; (n = in.read(buffer)) > 0; ) {
        digest.update(buffer, 0, n);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void fail(String message) {
    System.err.println("select-invoices: " + message);
    System.exit(2);
  }

  record Options(
      List<Path> exports, int count, int scans, boolean all, boolean apply, boolean force) {

    static Options parse(String[] args) {
      var exports = new ArrayList<Path>();
      int count = 20;
      int scans = 5;
      boolean all = false;
      boolean apply = false;
      boolean force = false;
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--count" -> count = Integer.parseInt(args[++i]);
          case "--scans" -> scans = Integer.parseInt(args[++i]);
          case "--all" -> all = true;
          case "--apply" -> apply = true;
          case "--force" -> force = true;
          default -> {
            if (args[i].startsWith("--")) {
              throw new IllegalArgumentException("unknown option " + args[i]);
            }
            exports.add(Path.of(args[i]));
          }
        }
      }
      if (exports.isEmpty()) {
        throw new IllegalArgumentException(
            "usage: select-invoices.sh <export-dir>... [--count 20] [--scans 5] [--all] [--apply]"
                + " [--force]");
      }
      return new Options(List.copyOf(exports), count, scans, all, apply, force);
    }
  }

  private SelectInvoices() {}

  static {
    // Silence PDFBox font warnings: they can name embedded fonts but add nothing here.
    java.util.logging.Logger.getLogger("org.apache.pdfbox").setLevel(java.util.logging.Level.OFF);
    java.util.logging.Logger.getLogger("org.apache.fontbox").setLevel(java.util.logging.Level.OFF);
  }
}
