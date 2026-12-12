package dev.pocket.agent;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local grammar v1. This has no access to Android, the agent, or any speech service. */
record QuickCommand(Action action, String name, String label, String body) {
    enum Action { DIAL, SMS }

    private static final Pattern SPACE = Pattern.compile("[\\p{Z}\\s]+");
    private static final Pattern WAKE = Pattern.compile("(?i)^hey[ ,]+jarvis(?:[ ,!?.]+|$)");
    private static final Pattern POLITE = Pattern.compile("^(please|can you|could you) ");
    private static final Pattern SAYING = Pattern.compile("(?i)[\\p{Z}\\s]saying[\\p{Z}\\s]");
    private static final Pattern FIRST = Pattern.compile(
        "(call|phone|dial|text|message|sms|send a (?:text|message) to) (.+?)(?: on (mobile|home|work))?");
    private static final Pattern LAST = Pattern.compile(
        "(.+?) (?:(ko (?:call|phone) karo|ne (?:call|phone) kar|को कॉल करो|ને કૉલ કર)"
        + "|ko message bhejo|ne message mokal|को मैसेज भेजो|ને મેસેજ મોકલ)");
    private static final Pattern WORD = Pattern.compile("\\p{L}[\\p{L}\\p{M}]*(?:[-'’]\\p{L}[\\p{L}\\p{M}]*)*");
    private static final Pattern UNSAFE = Pattern.compile("[\\p{Cc}\\u202a-\\u202e\\u2066-\\u2069&&[^\\n\\t]]");
    private static final Set<String> RESERVED = Set.of(
        "and","or","then","not","don't","don’t","dont","never","no","yes","cancel","stop","hey","jarvis",
        "call","phone","dial","send","text","message","sms","whatsapp","signal","telegram","saying",
        "on","to","via","using","please","ko","ne","karo","kar","mat","nahi","nahin","nathi","aur","ane",
        "को","कॉल","करो","मत","नहीं","और","या","ને","કૉલ","કર","કરો","નહીં","અને","અથવા");

    static String key(String s) {
        return SPACE.matcher(Normalizer.normalize(s.toLowerCase(Locale.ROOT), Normalizer.Form.NFC))
            .replaceAll(" ").trim();
    }

    static boolean validName(String name) {
        if (name.length() > 100) return false;
        String[] words = key(name).split(" ");
        if (words.length > 5) return false;
        for (String word : words) {
            if (!WORD.matcher(word).matches()) return false;
            for (String part : word.split("-")) if (RESERVED.contains(part)) return false;
        }
        return true;
    }

    static boolean validBody(String body) {
        return body != null && body.length() <= 1600 && !key(body).isEmpty() && !UNSAFE.matcher(body).find();
    }

    static QuickCommand parse(String raw, boolean woke) {
        if (raw == null || raw.length() > 2048 || UNSAFE.matcher(raw).find()) return null;
        // Identify the span before normalizing anything. Do not trim the message or parse it recursively.
        Matcher saying = SAYING.matcher(raw);
        String body = null;
        if (saying.find()) {
            body = raw.substring(saying.end());
            if (!validBody(body)) return null;
            raw = raw.substring(0, saying.start());
        }
        String s = key(raw).replaceFirst("[?.!।]+$", "").trim();
        if (woke) s = WAKE.matcher(s).replaceFirst("");
        s = POLITE.matcher(s).replaceFirst("");
        Matcher first = FIRST.matcher(s);
        Matcher last = LAST.matcher(s);
        Action action;
        String name, label = null;
        if (first.matches()) {
            action = switch (first.group(1)) {
                case "call", "phone", "dial" -> Action.DIAL;
                default -> Action.SMS;
            };
            name = first.group(2);
            label = first.group(3);
        } else if (last.matches()) {
            action = last.group(2) != null ? Action.DIAL : Action.SMS;
            name = last.group(1);
        } else return null;
        if (!validName(name) || (body != null && action != Action.SMS)) return null;
        return new QuickCommand(action, name, label, body);
    }

    static QuickCommand agree(List<String> finals, boolean woke) {
        if (finals == null || finals.isEmpty()) return null;
        QuickCommand first = parse(finals.get(0), woke);
        if (first == null) return null;
        for (int i = 1; i < finals.size(); i++)
            if (!first.equals(parse(finals.get(i), woke))) return null;
        return first;
    }

    // A tiny suggestion dictionary, not automatic aliases or an unrestricted fuzzy search.
    private static final Map<String, Set<String>> SUGGESTIONS = Map.of(
        "rudrakumar", Set.of("rundra", "रुद्र", "રુદ્ર", "rudra kumar"),
        "riya shah", Set.of("ria"), "riya", Set.of("ria"), "ria", Set.of("riya"));

    record Phone(String label, String number) {
        String masked() {
            return label + " · ending " + number.substring(number.length() - 2);
        }
    }

    static String number(String raw) {
        if (raw == null || raw.length() > 48 || !raw.matches("[+0-9() .-]+")) return null;
        String digits = raw.replaceAll("[() .-]", "");
        return digits.matches("(?:\\+[1-9]|[0-9])[0-9]{6,14}") ? digits : null;
    }

    record Person(String id, String display, String alias, List<Phone> phones) {
        Person { phones = List.copyOf(phones); }

        boolean exact(String query) { return key(display).equals(query) || key(alias).equals(query); }

        boolean matches(String query) {
            String name = key(display);
            if (exact(query) || List.of(name.split(" ")).contains(query)) return true;
            if (query.matches("[a-z]{4,}") && name.startsWith(query)) return true;
            return SUGGESTIONS.getOrDefault(name, Set.of()).contains(query);
        }

        List<Phone> options(String label) {
            Map<String,Phone> distinct = new LinkedHashMap<>();
            for (Phone phone : phones) {
                if ((label == null || label.equals(phone.label)) && phone.number.equals(number(phone.number)))
                    distinct.putIfAbsent(phone.number, phone);
            }
            return List.copyOf(distinct.values());
        }

        String summary() {
            ArrayList<String> labels = new ArrayList<>();
            for (Phone phone : options(null)) labels.add(phone.masked());
            return display + "\n" + String.join("  /  ", labels);
        }
    }

    record Book(String revision, List<Person> people) {
        Book { people = List.copyOf(people); }

        List<Person> candidates(String query) {
            ArrayList<Person> matches = new ArrayList<>();
            for (Person person : people) if (person.matches(query)) matches.add(person);
            return matches;
        }

        boolean shared(Person selected, Phone endpoint) {
            for (Person other : people) {
                if (selected.id.equals(other.id)) continue;
                for (Phone phone : other.phones) if (phone.number.equals(endpoint.number)) return true;
            }
            return false;
        }
    }

    static int choice(String reply, List<String> labels) {
        String value = key(reply).replaceFirst("[?.!।]+$", "").trim();
        int ordinal = switch (value) {
            case "first", "the first one", "one", "1" -> 0;
            case "second", "the second one", "two", "2" -> 1;
            case "third", "the third one", "three", "3" -> 2;
            default -> -1;
        };
        if (ordinal >= 0) {
            // “One” could be a name. Never privilege list order over a competing literal reading.
            for (String label : labels) if (value.equals(key(label))) return -1;
            return ordinal < labels.size() ? ordinal : -1;
        }
        int result = -1;
        for (int i = 0; i < labels.size(); i++) if (value.equals(key(labels.get(i)))) {
            if (result != -1) return -1;
            result = i;
        }
        return result;
    }

    record Review(UUID token, UUID session, String revision, Person person, Phone phone,
                  Action action, String body, String handler, int permissions, long created) {}

    /** The only authorization is the current review button. Consume before attempting the launch. */
    static final class Gate {
        private Review pending;
        synchronized void bind(Review review) { pending = review; }
        synchronized void cancel() { pending = null; }
        synchronized boolean tap(Review current, long now, boolean visibleAndUnlocked) {
            Review saved = pending;
            pending = null;
            return saved != null && saved.equals(current) && visibleAndUnlocked
                && now >= saved.created && now - saved.created < 20_000;
        }
    }
}
