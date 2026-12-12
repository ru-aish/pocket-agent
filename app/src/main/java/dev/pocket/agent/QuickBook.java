package dev.pocket.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.telephony.PhoneNumberUtils;
import java.util.Locale;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import static dev.pocket.agent.QuickCommand.Book;
import static dev.pocket.agent.QuickCommand.Person;

/** User-owned snapshots, not an address-book index. No queries except the row a picker returned. */
final class QuickBook {
    static final List<String> LABELS = List.of("mobile", "work", "home");
    private static final java.util.concurrent.locks.ReentrantLock WRITE = new java.util.concurrent.locks.ReentrantLock();
    private final SharedPreferences prefs;

    QuickBook(Context context) {
        prefs = context.getSharedPreferences("quick-recipients", Context.MODE_PRIVATE);
    }

    // Never infer a dialing region from the UI language, device locale or current network.
    static String canonical(String raw, String region) {
        String clean = QuickCommand.number(raw);
        if (clean == null) return null;
        String iso = region.trim().toUpperCase(Locale.ROOT);
        if (clean.startsWith("+")) iso = "ZZ";
        else if (!List.of(Locale.getISOCountries()).contains(iso)) return null;
        String e164 = PhoneNumberUtils.formatNumberToE164(clean, iso);
        return e164 != null && e164.equals(QuickCommand.number(e164)) ? e164 : null;
    }

    Book read() {
        // Never accept the in-memory value which SharedPreferences publishes before commit returns.
        if (!WRITE.tryLock()) return null;
        try {
            String raw = prefs.getString("book", null);
            if (raw == null) return new Book("", List.of());
            JSONObject json = new JSONObject(raw);
            JSONArray people = json.getJSONArray("people");
            ArrayList<Person> entries = new ArrayList<>();
            for (int i = 0; i < people.length(); i++) {
                JSONObject item = people.getJSONObject(i);
                ArrayList<QuickCommand.Phone> numbers = new ArrayList<>();
                for (String label : LABELS) if (item.has(label)) {
                    String value = item.getString(label);
                    if (!value.equals(canonical(value, ""))) return null;
                    numbers.add(new QuickCommand.Phone(label, value));
                }
                entries.add(new Person(item.getString("id"), item.getString("name"),
                    item.getString("alias"), numbers));
            }
            return new Book(json.getString("revision"), entries);
        } catch (RuntimeException | JSONException invalid) {
            return null; // Never search a partial book.
        } finally { WRITE.unlock(); }
    }

    // Call from a worker. A null result is neither a successful edit nor a usable review.
    Book replace(Book before, Person old, Person replacement) {
        if (!WRITE.tryLock()) return null;
        try {
            if (!before.equals(read())) return null;
            ArrayList<Person> people = new ArrayList<>(before.people());
            if (old != null && !people.remove(old)) return null;
            if (replacement != null) people.add(replacement);
            JSONArray entries = new JSONArray();
            for (Person person : people) {
                JSONObject item = new JSONObject().put("id", person.id())
                    .put("name", person.display()).put("alias", person.alias());
                for (QuickCommand.Phone endpoint : person.phones()) item.put(endpoint.label(), endpoint.number());
                entries.put(item);
            }
            JSONObject book = new JSONObject().put("revision", UUID.randomUUID().toString()).put("people", entries);
            String previous = prefs.getString("book", null);
            if (!prefs.edit().putString("book", book.toString()).commit()) {
                // Even a failed disk write can have updated the process cache.
                prefs.edit().putString("book", previous).commit();
                return null;
            }
            return read();
        } catch (RuntimeException | JSONException invalid) {
            return null;
        } finally { WRITE.unlock(); }
    }

    static String pickedNumber(String raw, String normalized) {
        String digits = QuickCommand.number(raw);
        if (digits == null) return null;
        if (normalized == null || normalized.trim().isEmpty()) return digits;
        if (!normalized.equals(canonical(normalized, ""))) return null;
        if (digits.startsWith("+")) return normalized.equals(digits) ? normalized : null;
        // Only use the picker-supplied E.164 value if it preserves all national digits.
        // A trunk prefix or ambiguous metadata needs a region supplied in the editor.
        int prefix = normalized.length() - digits.length() - 1;
        return prefix >= 1 && prefix <= 3 && normalized.endsWith(digits) ? normalized : digits;
    }

    static Person picked(Context context, Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme())
                || !ContactsContract.AUTHORITY.equals(uri.getAuthority())
                || uri.getLastPathSegment() == null || !uri.getLastPathSegment().matches("[0-9]+")) return null;
        String[] projection = { Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.MIMETYPE,
            Phone._ID, Phone.NORMALIZED_NUMBER };
        try (Cursor cursor = context.getContentResolver().query(uri, projection, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst() || cursor.getCount() != 1
                    || !Phone.CONTENT_ITEM_TYPE.equals(cursor.getString(3))
                    || !uri.getLastPathSegment().equals(cursor.getString(4))) return null;
            String name = cursor.getString(0);
            String digits = pickedNumber(cursor.getString(1), cursor.getString(5));
            if (name == null || digits == null) return null;
            String label = switch (cursor.getInt(2)) {
                case Phone.TYPE_WORK -> "work";
                case Phone.TYPE_HOME -> "home";
                case Phone.TYPE_MOBILE -> "mobile";
                default -> null;
            };
            if (label == null) return null;
            return new Person(UUID.randomUUID().toString(), name, "", List.of(new QuickCommand.Phone(label, digits)));
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
