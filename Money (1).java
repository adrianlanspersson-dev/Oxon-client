package se.auktion;

import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads payment messages. Only whole lines count, so chat like "Bob: Al paid you $5" is ignored. */
class Money {
    record Payment(boolean received, String name, double amount) {}

    private static final String NAME = "(?<name>\\.?\\w{1,16})";
    private static final String AMOUNT = "\\$? ?(?<amount>\\d[\\d,]*(?:\\.\\d+)? ?[kmbt]?)";
    // A rank like [VIP] or a few symbols may stand in front. Player chat has more than that.
    private static final String PREFIX = "(?:\\[[^\\]:]{1,16}\\] ?|[^\\p{L}\\p{N}:._$\\[<]{1,4} ?)?";
    private static final Pattern[] RECEIVED = {
            line(NAME + " (?:has )?paid you " + AMOUNT),
            line("you were paid " + AMOUNT + " by " + NAME),
            line("you (?:have )?received " + AMOUNT + " from " + NAME)
    };
    private static final Pattern SENT = line("you (?:have )?paid " + NAME + " " + AMOUNT);
    // Some servers write with small capital letters; these are the ones for a to z
    private static final String SMALL = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡxʏᴢ";

    private static Pattern line(String body) {
        return Pattern.compile("^" + PREFIX + body + "[.!]?$", Pattern.CASE_INSENSITIVE);
    }

    /** Removes color codes, fancy letters and double spaces. */
    static String clean(String text) {
        String plain = Normalizer.normalize(text.replaceAll("§.", ""), Normalizer.Form.NFKC);
        StringBuilder out = new StringBuilder();
        for (char c : plain.toCharArray()) {
            int i = SMALL.indexOf(c);
            out.append(i >= 0 ? (char) ('a' + i) : c == 'ꞯ' ? 'q' : c);
        }
        return out.toString().replaceAll("\\s+", " ").trim();
    }

    /** Returns null if the line is not a payment. */
    static Payment read(String text) {
        String line = clean(text);
        for (Pattern pattern : RECEIVED) {
            Matcher m = pattern.matcher(line);
            if (m.matches()) return new Payment(true, m.group("name"), amount(m.group("amount")));
        }
        Matcher m = SENT.matcher(line);
        return m.matches() ? new Payment(false, m.group("name"), amount(m.group("amount"))) : null;
    }

    static double amount(String s) {
        s = s.replace(",", "").replace(" ", "").toLowerCase();
        int unit = "kmbt".indexOf(s.charAt(s.length() - 1));
        if (unit >= 0) s = s.substring(0, s.length() - 1);
        return Double.parseDouble(s) * Math.pow(1000, unit + 1);
    }
}
