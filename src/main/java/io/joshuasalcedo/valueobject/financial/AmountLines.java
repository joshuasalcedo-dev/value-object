package io.joshuasalcedo.valueobject.financial;

import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The lines of a document that end in an amount, by what their words say it is: a total, a subtotal, the tax, the cash
 * given, the change. A till's receipt has no other structure to read, and its scan has misread letters and stray spaces.
 */
final class AmountLines {

    /** What the words before an amount say it is. */
    enum Role { TOTAL, NET, GROSS, FEES, SUBTOTAL, TAX, CASH, CHANGE, ROUNDING, OTHER }

    /**
     * One such line.
     *
     * @param line    its index
     * @param label   the words before the amount, as printed
     * @param printed the amount as printed
     * @param amount  the amount
     * @param role    what it is
     * @param rank    how strongly the words say so; lower is stronger
     * @param cents   whether the amount is written as one ({@code 4.90}, {@code 16.000}), not as a bare count
     */
    record Entry(int line, String label, String printed, BigDecimal amount, Role role, int rank, boolean cents) {}

    private static final Pattern AMOUNT = Pattern.compile(
            "(?<![\\d.,:/])[(-]?\\s?(\\d{1,3}(?:[.,] ?\\d{3})+(?:[.,] ?\\d{2})?|\\d+[.,] ?\\d{2}|\\d+)(?![\\d:/%]|[.,]\\d)");
    private static final Pattern CURRENCY = Pattern.compile("[$€£¥₱₹₩฿₫]|\\b(?:rm|rp|idr|myr|usd|php|sgd|eur|gbp|inr|thb|aud)\\b\\.?");
    private static final Pattern NOT_WORDS = Pattern.compile("[^\\p{L}]+");
    private static final Pattern WITH_TAX = Pattern.compile("\\b(?:incl?|inclusive|including|included|includes|with)\\b.*");

    private static final Pattern SUBTOTAL = Pattern.compile("\\bsub ?total\\b|\\btotal\\b.*\\b(?:excl?|excluding|exclusive|before)\\b");
    private static final Pattern NOT_A_TOTAL = Pattern.compile(
            "\\b(?:qty|quantity|items?|discounts?|disc|savings?|saved|points?|pcs|units?|count|diskon|rounding|cost|weight|hours?)\\b");
    private static final Pattern TAX = Pattern.compile("\\b(?:gst|tax|vat|sst|pajak|ppn|buwis|iva|tva|mwst)\\b");
    private static final Pattern ROUNDING = Pattern.compile("\\b(?:round(?:ing|ed)?|pembulatan)\\b");
    private static final Pattern CHANGE = Pattern.compile("\\b(?:change|changed|kembali|kembalian|sukli)\\b");
    private static final Pattern CASH = Pattern.compile(
            "\\b(?:cash|tunai|tender|tendered|paid|payment|visa|master|mastercard|card|debit|received|ibinayad|bayad)\\b");
    private static final Pattern STRONG = Pattern.compile("\\bgrand total\\b|\\b(?:total|amount|amt|balance|net|nett)\\b.*\\b(?:due|payable|to pay)\\b"
            + "|\\bnett? (?:total|amount|amt|sales)\\b|\\btotal nett?\\b|^nett$|\\btotal\\b.*\\brounded\\b|\\brounded total\\b|\\btotal after\\b");
    private static final Pattern TOTAL = Pattern.compile("\\btotal\\b|\\bjumlah\\b|\\bkabuuan\\b|\\bkabuuang halaga\\b");
    private static final Pattern NET = Pattern.compile("^(?:total )?nett?(?: (?:sales|total|amount|revenue|income|earnings|payout))?$");
    private static final Pattern GROSS = Pattern.compile("^(?:total )?gross(?: (?:sales|total|amount|revenue|income|earnings))?$");
    private static final Pattern FEES = Pattern.compile("^(?:total )?(?:fees?|commissions?)$");

    private final List<Entry> entries = new ArrayList<>();
    private boolean cents;

    private AmountLines() {}

    static AmountLines of(List<String> lines) {
        AmountLines out = new AmountLines();
        for (int i = 0; i < lines.size(); i++) out.read(lines, i);
        return out;
    }

    private void read(List<String> lines, int i) {
        String line = lines.get(i);
        String first = null;
        String printed = null;
        int start = line.length();
        int amounts = 0;
        Matcher m = AMOUNT.matcher(line);
        while (m.find()) {
            if (hasFraction(m.group(1))) amounts++;
            if (first == null || !hasFraction(first)) start = m.start();
            if (first == null || hasFraction(m.group(1))) printed = m.group();
            if (first == null || !hasFraction(first)) first = m.group(1);
        }
        String label = words(line.substring(0, start));
        if (label.isEmpty() || label.length() > 45) return;
        Role role = role(label);
        int at = i;
        if (printed == null) {
            // the words alone, their amount alone on the next line
            if (role == Role.OTHER) return;
            for (at = i + 1; at < lines.size() && lines.get(at).isBlank(); at++) { /* the next line with anything on it */ }
            if (at >= lines.size() || at > i + 2) return;
            Matcher alone = AMOUNT.matcher(lines.get(at));
            if (!alone.find() || !words(lines.get(at)).isEmpty() || !hasFraction(alone.group(1))) return;
            printed = alone.group();
        }
        BigDecimal amount = value(printed);
        if (amount == null) return;
        boolean fraction = hasFraction(printed);
        if (fraction && !printed.contains(" ")) cents = true;
        int rank = role != Role.TOTAL ? 0 : STRONG.matcher(label).find() ? 0 : 1;
        if (amounts > 1) rank += 2;                          // a row of a summary ("Total  7.50  0.45"), not the total
        entries.add(new Entry(at, line.substring(0, Math.min(start, line.length())).strip(), printed.strip(), amount, role, rank, fraction));
    }

    private static boolean hasFraction(String s) {
        return s.indexOf('.') >= 0 || s.indexOf(',') >= 0;
    }

    /** The words of a label, lower case, with the currency left out and digits a scan reads for letters put right. */
    private static String words(String s) {
        String lower = CURRENCY.matcher(s.toLowerCase(Locale.ROOT)).replaceAll(" ");
        StringBuilder out = new StringBuilder(lower);
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (c != '0' && c != '1' && c != '|') continue;
            boolean inWord = i > 0 && Character.isLetter(out.charAt(i - 1)) && (i + 1 == out.length() || !Character.isDigit(out.charAt(i + 1)));
            if (inWord) out.setCharAt(i, c == '0' ? 'o' : 'l');
        }
        return NOT_WORDS.matcher(out).replaceAll(" ").strip();
    }

    private static Role role(String label) {
        if (NET.matcher(label).matches()) return label.equals("nett") ? Role.TOTAL : Role.NET;
        if (GROSS.matcher(label).matches()) return Role.GROSS;
        if (FEES.matcher(label).matches()) return Role.FEES;
        if (SUBTOTAL.matcher(label).find()) return Role.SUBTOTAL;
        String bare = WITH_TAX.matcher(label).replaceAll("").strip();   // "total incl gst" is a total, "total gst" a tax
        if (CHANGE.matcher(bare).find()) return Role.CHANGE;
        boolean strong = STRONG.matcher(bare).find();
        if (strong || TOTAL.matcher(bare).find()) {
            if (TAX.matcher(bare).find()) return Role.TAX;
            return !strong && NOT_A_TOTAL.matcher(bare).find() ? Role.OTHER : Role.TOTAL;
        }
        if (ROUNDING.matcher(bare).find()) return Role.ROUNDING;
        if (TAX.matcher(bare).find()) return Role.TAX;
        return CASH.matcher(bare).find() ? Role.CASH : Role.OTHER;
    }

    /** {@code "1,250.00"}, {@code "16.000"} (thousands), {@code "4,62"} and {@code "263, 02"} (a misread point). */
    static @Nullable BigDecimal value(String printed) {
        boolean negative = printed.contains("-") || printed.contains("(");
        String n = printed.replaceAll("[^\\d.,]", "");
        int last = Math.max(n.lastIndexOf('.'), n.lastIndexOf(','));
        String whole = last < 0 || n.length() - last - 1 == 3 ? n : n.substring(0, last);
        String fraction = whole.length() == n.length() ? "" : n.substring(last);
        try {
            BigDecimal v = new BigDecimal(whole.replaceAll("[.,]", "") + fraction.replace(',', '.'));
            return negative ? v.negate() : v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    List<Entry> all() {
        return entries;
    }

    /** The last line of that role with an amount written as one, else the last. */
    Optional<Entry> last(Role role) {
        Entry best = null;
        for (Entry e : entries) if (e.role() == role && (best == null || e.cents() || !best.cents())) best = e;
        return Optional.ofNullable(best);
    }

    /**
     * The total. Where the cash less the change is one of the amounts named a total, it is that one; else the one the
     * strongest words name, the last of them, as a rounded total follows the one before rounding.
     */
    Optional<Entry> total() {
        List<Entry> named = entries.stream().filter(e -> (e.role() == Role.TOTAL || e.role() == Role.NET)
                && e.amount().signum() > 0 && (e.cents() || !cents)).toList();
        Optional<BigDecimal> paid = paidLessChange();
        if (paid.isPresent()) {
            for (Entry e : named) if (e.amount().compareTo(paid.get()) == 0) return Optional.of(e);
        }
        Entry best = null;
        for (Entry e : named) if (best == null || e.rank() <= best.rank()) best = e;
        return Optional.ofNullable(best);
    }

    /** The cash given less the change, when both are printed and it is an amount. */
    Optional<BigDecimal> paidLessChange() {
        Optional<Entry> cash = last(Role.CASH);
        Optional<Entry> change = last(Role.CHANGE);
        if (cash.isEmpty() || change.isEmpty() || cash.get().cents() != change.get().cents() && change.get().amount().signum() != 0) return Optional.empty();
        BigDecimal net = cash.get().amount().abs().subtract(change.get().amount().abs());
        return net.signum() > 0 ? Optional.of(net) : Optional.empty();
    }

    boolean has(Role role) {
        return entries.stream().anyMatch(e -> e.role() == role);
    }

    /** Whether the lines are those of a sale: a total, and what was paid, taxed or added up to it. */
    boolean isSale() {
        if (total().isEmpty()) return false;
        return has(Role.CASH) || has(Role.CHANGE) || has(Role.SUBTOTAL) || has(Role.TAX);
    }
}
