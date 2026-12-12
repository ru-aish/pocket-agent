package dev.pocket.agent;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.ContactsContract;
import android.text.InputType;
import android.view.Display;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import static dev.pocket.agent.QuickCommand.*;

/** A one-screen mic owner. No agent prompt, subscription, authorization by speech or automatic retry. */
public final class QuickCommandsActivity extends Activity {
    private static final int PICK_PHONE = 21;
    private static final String[] LANGUAGES = { "en-IN", "hi-IN", "gu-IN", "en-US" };
    private static final String[] NAMES = { "English (India)", "हिन्दी", "ગુજરાતી", "English (US)" };
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final Gate gate = new Gate();
    private QuickScreen ui;
    private QuickBook store;
    QuickHandoff handoff = new QuickHandoff();
    QuickSpeech.Factory speechFactory = QuickSpeech::new;
    private QuickSpeech speech;
    private boolean resumed, sensitive, ownsMic, privateWindow;
    private Person picked;
    private String notice;
    private int language;
    private UUID session;
    private Book book;
    private QuickCommand command;
    private Person person;
    private Phone phone;

    static boolean onPhone(Activity host) {
        return onPhone(host.getDisplay(), host.getWindow().getDecorView().getDisplay());
    }

    static boolean onPhone(Display activity, Display decor) {
        // Decor has no display until attached. On reparent, reject disagreement in either direction.
        return activity != null && activity.getDisplayId() == Display.DEFAULT_DISPLAY
            && (decor == null || decor.getDisplayId() == Display.DEFAULT_DISPLAY);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if (!onPhone(this)) { finish(); return; }
        setTitle(dev.pocket.android.AndroidScreenBackend.PRIVATE_TITLE);
        getWindow().getDecorView().getViewTreeObserver().addOnPreDrawListener(() -> {
            if (onPhone(this)) return true;
            // A task can move displays without creating a new activity. Never draw a private frame there.
            leaveDisplay();
            return false;
        });
        store = new QuickBook(this);
        ui = new QuickScreen(this, this::interactive);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!onPhone(this)) { leaveDisplay(); return; }
        privateWindow = PrivateWindow.tryEnter();
        if (!privateWindow) {
            android.widget.Toast.makeText(this, "Screen tools are busy. Try Quick commands again.",
                android.widget.Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private void leaveDisplay() {
        if (isFinishing()) return;
        releaseCommand();
        releaseWindow();
        finish();
    }

    private void releaseWindow() {
        if (privateWindow) PrivateWindow.leave();
        privateWindow = false;
    }

    @Override protected void onStop() {
        releaseWindow();
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        if (!privateWindow || !onPhone(this)) { leaveDisplay(); return; }
        ownsMic = !VoiceListeningService.isRunning() && !SubscriptionVoiceService.isRunning();
        if (ownsMic) WakeWordService.pauseForLocalMic();
        resumed = true;
        Person imported = picked;
        picked = null;
        if (!unlocked()) { finish(); return; }
        home(notice);
        notice = null;
        if (imported != null && book != null) editor(null, imported);
    }

    private void releaseCommand() {
        resumed = false;
        clear();
        if (ui != null) ui.clear();
        if (ownsMic) WakeWordService.resumeAfterLocalMic();
        ownsMic = false;
    }

    @Override protected void onPause() {
        releaseCommand();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (resumed && !onPhone(this)) { leaveDisplay(); return; }
        if (!hasFocus && resumed && (sensitive || speech != null)) home("Interrupted. Start again.");
    }

    private boolean unlocked() {
        return getSystemService(PowerManager.class).isInteractive()
            && !getSystemService(KeyguardManager.class).isKeyguardLocked();
    }

    private boolean interactive() {
        return resumed && onPhone(this) && hasWindowFocus() && !isFinishing() && !isDestroyed() && unlocked();
    }

    private void clear() {
        session = null;
        sensitive = false;
        gate.cancel();
        timer.removeCallbacksAndMessages(null);
        if (speech != null) { speech.close(); speech = null; }
        book = null;
        command = null;
        person = null;
        phone = null;
    }

    private void home() { home(""); }

    private void home(String message) {
        clear();
        ui.title("Quick commands");
        if (!ownsMic || VoiceListeningService.isActive() || SubscriptionVoiceService.isActive()) {
            ui.detail("End your current voice conversation before using Quick commands.");
            ui.button("Close", true, this::finish);
            return;
        }
        if (message != null && !message.isEmpty()) ui.detail(message);
        ui.note("Only on this screen. Normal wake listening pauses here. Nothing is called or sent automatically.");
        book = store.read();
        if (book == null) {
            ui.note("Saved recipients unavailable. No command can run.");
        } else if (book.people().isEmpty()) {
            ui.detail("Who can you reach?");
            ui.note("Add a phone number and an optional shortcut. Only the people you save here can match.");
            ui.button("Add recipient", true, () -> editor(null, null));
        } else {
            EditText input = ui.field("Call a name or text someone saying…", "", true);
            ui.button("Prepare", true, () -> command(List.of(value(input)), false));
            ui.button("Listen now", false, () -> speak(false, results -> command(results, false)));
            ui.button("Wait for Hey Jarvis", false, () -> speak(true, results -> command(results, true)));
            ui.note("Say “Call Alex on work” or “Message Alex saying I’m here”. Wake waits 30 seconds. Pause after “Hey Jarvis”, then tap Speak command or type.");
            ui.button("Speech · " + NAMES[language], false, () -> {
                language = (language + 1) % LANGUAGES.length;
                home();
            });
            ui.button("Saved recipients · " + book.people().size(), false, this::recipients);
        }
        ui.button("Close", false, this::finish);
    }

    private void recipients() {
        sensitive = true;
        ui.title("Saved recipients");
        ui.note("Local copies only. If a number changes, edit it here or pick it again.");
        ui.button("Add recipient", true, () -> editor(null, null));
        for (Person entry : book.people()) {
            String alias = entry.alias().isEmpty() ? "" : " · “" + entry.alias() + "”";
            ui.button(entry.summary() + alias, false, () -> editor(entry, entry));
        }
        cancel();
    }

    private void editor(Person old, Person initial) {
        sensitive = true;
        ui.title(old == null ? "Add recipient" : "Edit recipient");
        ui.note("Save a local copy on this phone. It won’t sync if a contact changes.");
        if (old == null && initial != null && !initial.phones().get(0).number().startsWith("+"))
            ui.detail("This contact has a local number. Enter its region below or add the country code before saving.");
        if (old == null) ui.button("Pick one phone number", false, () -> {
            try {
                startActivityForResult(new Intent(Intent.ACTION_PICK)
                    .setType(ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE), PICK_PHONE);
            } catch (RuntimeException unavailable) { home("Picker unavailable. Add a number manually."); }
        });
        EditText name = ui.field("Name", initial == null ? "" : initial.display(), false);
        EditText alias = ui.field("Shortcut (optional)", initial == null ? "" : initial.alias(), false);
        List<EditText> numbers = new ArrayList<>();
        for (String label : QuickBook.LABELS) {
            List<Phone> options = initial == null ? List.of() : initial.options(label);
            EditText field = ui.field(label, options.isEmpty() ? "" : options.get(0).number(), false);
            field.setInputType(InputType.TYPE_CLASS_PHONE);
            numbers.add(field);
        }
        EditText region = ui.field("Region for local numbers (e.g. IN)", "", false);
        TextView help = ui.note("Include + and the country code, or enter a two-letter region above.");
        ui.button("Save recipient", true, () -> {
            String display = value(name).trim(), shortcut = value(alias).trim();
            if (!validName(display) || (!shortcut.isEmpty() && !validName(shortcut))) {
                help.setText("Use a name and optional shortcut without numbers or command words.");
                return;
            }
            List<Phone> slots = new ArrayList<>();
            for (int i = 0; i < numbers.size(); i++) {
                String raw = value(numbers.get(i)).trim();
                if (raw.isEmpty()) continue;
                String digits = QuickBook.canonical(raw, value(region));
                if (digits == null) { help.setText("Use a valid international number or specify its region."); return; }
                slots.add(new Phone(QuickBook.LABELS.get(i), digits));
            }
            if (slots.isEmpty()) { help.setText("Enter a phone number."); return; }
            String id = old == null ? UUID.randomUUID().toString() : old.id();
            save(old, new Person(id, display, shortcut, slots));
        });
        if (old != null) ui.button("Remove recipient", false, () -> {
            ui.title("Remove " + old.display() + "?");
            ui.note("Only this local copy and its shortcut will be removed.");
            ui.button("Remove", true, () -> save(old, null));
            cancel();
        });
        cancel();
    }

    private void save(Person old, Person replacement) {
        persist(old, replacement, this::home);
    }

    private void persist(Person old, Person replacement, Runnable saved) {
        Book expected = book;
        UUID attempt = session = UUID.randomUUID();
        gate.cancel();
        timer.removeCallbacksAndMessages(null);
        ui.title("Saving…");
        new Thread(() -> {
            Book written = store.replace(expected, old, replacement);
            runOnUiThread(() -> {
                if (!attempt.equals(session) || !resumed || isFinishing()) return;
                if (written == null || !written.equals(store.read())) {
                    home("Couldn’t confirm the change. Check saved recipients.");
                    return;
                }
                book = written;
                saved.run();
            });
        }, "QuickRecipientSave").start();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_PHONE || result != RESULT_OK || data == null || !unlocked()) return;
        picked = QuickBook.picked(this, data.getData());
        if (picked == null) notice = "Couldn’t read that number. Enter it manually.";
    }

    private void speak(boolean wake, Consumer<List<String>> callback) {
        if (Build.VERSION.SDK_INT < 33) { home("Use typing. Local speech needs Android 13 or later."); return; }
        if (!mic()) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 22);
            return; // New tap after permission prompt, never resume a pending request.
        }
        if (VoiceListeningService.isActive() || SubscriptionVoiceService.isActive() || WakeWordService.isListening()) {
            home("End the other voice session first.");
            return;
        }
        ui.title(wake ? "Local wake" : "Local speech");
        TextView status = ui.detail(wake ? "Starting wake detector…" : "Checking offline speech…");
        ui.note(NAMES[language] + " · No cloud fallback");
        cancel();
        speech = speechFactory.create(this, status::setText, results -> {
            speech = null;
            if (!interactive()) return;
            if (!mic() || results == null || results.isEmpty() || results.stream().anyMatch(java.util.Objects::isNull)) {
                home("No verified offline result. Type instead or check the installed speech language.");
            } else callback.accept(results);
        });
        if (!wake) { speech.start(LANGUAGES[language]); return; }
        speech.waitForWake(() -> {
            speech = null;
            if (!interactive() || !mic()) { home("Wake cancelled."); return; }
            ui.title("Heard Hey Jarvis");
            ui.note("Tap to speak, or type a command. Only the next turn is recognized.");
            ui.button("Speak command", true, () -> speak(false, callback));
            EditText commandText = ui.field("Type a command", "", true);
            ui.button("Prepare", false, () -> command(List.of(value(commandText)), false));
            cancel();
        });
    }

    private boolean mic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void reply(Consumer<String> accept, boolean literal) {
        ui.button("Speak a reply", false, () -> speak(false, finals -> {
            String first = finals.get(0);
            for (String option : finals) {
                if (!(literal ? first.equals(option) : key(first).equals(key(option)))) {
                    home("I heard different replies. Try again."); return;
                }
            }
            String control = key(first).replaceFirst("[?.!।]+$", "").trim();
            if (control.equals("cancel") || (!literal && control.equals("no"))) { home(); return; }
            accept.accept(literal ? first : control);
        }));
    }

    private void command(List<String> finals, boolean woke) {
        command = agree(finals, woke);
        if (command == null) { home("Try one clear call or text command."); return; }
        session = UUID.randomUUID();
        sensitive = true;
        List<Person> matches = book.candidates(command.name());
        if (matches.isEmpty()) { home("No match. Check your saved recipients."); return; }
        if (matches.size() == 1 && matches.get(0).exact(command.name())) {
            select(matches.get(0));
            return;
        }
        boolean verify = matches.size() == 1;
        ui.title(verify ? "Did you mean " + matches.get(0).display() + "?" : "Which person?");
        HashSet<String> seen = new HashSet<>();
        ArrayList<String> labels = new ArrayList<>();
        for (Person match : matches) {
            if (!seen.add(key(match.summary()))) { home("Indistinguishable matches. Edit saved recipients."); return; }
            labels.add(match.display());
            ui.button(match.summary(), true, () -> select(match));
        }
        reply(answer -> {
            int index = verify && answer.equals("yes") ? 0 : choice(answer, labels);
            if (index >= 0) select(matches.get(index)); else home("No selection. Try again.");
        }, false);
        cancel();
    }

    private void select(Person selected) {
        person = selected;
        List<Phone> options = selected.options(command.label());
        if (options.isEmpty()) { home("No saved number for that label."); return; }
        if (options.size() == 1) { endpoint(options.get(0)); return; }
        ui.title("Which number?");
        ui.detail(person.display());
        ArrayList<String> labels = new ArrayList<>();
        for (Phone option : options) {
            labels.add(option.label());
            ui.button(option.masked(), true, () -> endpoint(option));
        }
        reply(answer -> {
            int index = choice(answer, labels);
            if (index >= 0) endpoint(options.get(index)); else home("No number selected.");
        }, false);
        cancel();
    }

    private void endpoint(Phone selected) {
        if (book.shared(person, selected)) { home("Shared number. Check your saved recipients."); return; }
        phone = selected;
        if (command.action() == Action.SMS && command.body() == null) body("");
        else review(command.body());
    }

    private void body(String initial) {
        gate.cancel();
        timer.removeCallbacksAndMessages(null);
        ui.title("What should it say?");
        ui.detail(person.display() + " · " + phone.masked());
        EditText message = ui.field("Message", initial, true);
        ui.button("Review draft", true, () -> review(value(message)));
        reply(this::review, true);
        cancel();
    }

    private int permissions() {
        return (mic() ? 1 : 0) | (checkSelfPermission(Manifest.permission.READ_CONTACTS)
            == PackageManager.PERMISSION_GRANTED ? 2 : 0);
    }

    private void review(String draft) {
        if (command.action() == Action.SMS && !validBody(draft)) {
            home("Enter a nonempty message up to 1,600 characters."); return;
        }
        String handler = handoff.resolve(this, command.action(), phone.number());
        if (handler == null) { home("No supported default app. Check Android settings."); return; }
        Review plan = new Review(UUID.randomUUID(), session, book.revision(), person, phone, command.action(),
            draft, handler, permissions(), SystemClock.elapsedRealtime());
        boolean dial = command.action() == Action.DIAL;
        ui.title(dial ? "Review call" : "Review text");
        ui.detail(person.display());
        ui.note(phone.masked());
        TextView message = dial ? null : ui.detail(draft);
        ui.note((dial ? "You’ll tap Call in the dialer." : "You’ll tap Send in Messages.")
            + " Review expires in 20 seconds.");
        gate.bind(plan);
        timer.postDelayed(() -> home("Review expired. Start again."), 20_000);
        ui.button(dial ? "Open dialer" : "Open draft", true, () -> open(plan, message));
        if (!dial) ui.button("Edit message", false, () -> body(draft));
        if (person.alias().isEmpty() && !person.exact(command.name())) {
            ui.button("Remember “" + command.name() + "” for " + person.display(), false, () -> {
                Person updated = new Person(person.id(), person.display(), command.name(), person.phones());
                persist(person, updated, () -> {
                    person = updated;
                    review(draft);
                });
            });
        }
        cancel();
    }

    private void open(Review plan, TextView message) {
        Book current = store.read();
        String handler = handoff.resolve(this, command.action(), phone.number());
        Review now = new Review(plan.token(), session, book.revision(), person, phone, command.action(),
            message == null ? null : message.getText().toString(), handler, permissions(), plan.created());
        if (!gate.tap(now, SystemClock.elapsedRealtime(), interactive() && book.equals(current))) {
            home("Review changed or expired. Start again."); return;
        }
        home();
        try { startActivity(QuickHandoff.prepare(plan)); }
        catch (RuntimeException unavailable) { home("Couldn’t open the selected app. Start again."); }
    }

    private void cancel() { ui.button("Cancel", false, this::home); }
    private static String value(EditText field) { return field.getText().toString(); }
}
