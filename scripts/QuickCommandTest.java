package dev.pocket.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import static dev.pocket.agent.QuickCommand.*;

/** Synthetic-only. Run with javac/java as in the Quick Commands workflow. */
public class QuickCommandTest {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Failed check " + (checks + 1));
        checks++;
    }

    public static void main(String[] args) {
        for (String example : List.of("Call Rudrakumar", "Hey Jarvis, please phone Rudrakumar",
                "dial RUDRAKUMAR!", "Could you call Rudrakumar?", "Rudrakumar ko call karo",
                "Rudrakumar ne phone kar", "Rudra को कॉल करो", "રુદ્ર ને કૉલ કર", "रुद्र को कॉल करो",
                "Call Rudy", "Call Rudra")) check(parse(example, true).action() == Action.DIAL);
        for (String example : List.of("Text Rudra", "Send a message to Rudra", "SMS Rudra",
                "Rudra ko message bhejo", "Rudra ne message mokal", "रुद्र को मैसेज भेजो",
                "રુદ્ર ને મેસેજ મોકલ")) check(parse(example, false).action() == Action.SMS);
        for (String body : List.of("call Mira then stop", "Meet at 6:30, OK?", "yes", "આવજો!",
                "saying STOP.", "  Keep  this\nline!  ", "  Call  Mira!"))
            check(body.equals(parse("Message Rudra saying " + body, true).body()));
        for (String invalid : List.of("", "Hey Jarvis", "yes", "Call", "Call 112", "Call *123#",
                "Call Rudra and Mira", "Message Rudra then call Mira", "Don’t call Rudra",
                "Rudra ko call mat karo", "Call Rudra saying hi", "WhatsApp Rudra", "I said call Rudra",
                "call Rudra or Mira", "call Rudra on office", "call Rudra and-dial",
                "Hey Jarvis Hey Jarvis call Rudra", "text Rudra saying   ", "text Rudra saying \u202eabc",
                "text Rudra via whatsapp", "never dial Rudra")) check(parse(invalid, true) == null);
        check(parse("Hey Jarvis call Rudra", false) == null);
        check(parse("Call Rudra on work", false).label().equals("work"));
        check("रुद्र".equals(parse("रुद्र को कॉल करो", false).name()));
        check("રુદ્ર".equals(parse("રુદ્ર ને કૉલ કર", false).name()));
        check(key("E\u0301").equals(key("é")));
        check(!key("મિલન").equals(key("મીલન")));
        check(agree(List.of("Call Rudra", "Dial Rudra"), false) != null);
        for (List<String> alternatives : List.of(List.of("call Rudra", "message Rudra"),
                List.of("call Rudra", "call Mira"), List.of("call Rudra", "do not call Rudra"),
                List.of("text Rudra saying 5", "text Rudra saying 6"),
                List.of("call Rudra on mobile", "call Rudra on home")))
            check(agree(alternatives, true) == null);
        check(agree(null, false) == null);
        check(agree(List.of(), false) == null);
        check(agree(Arrays.asList("call Rudra", null), false) == null);
        Phone mobile = new Phone("mobile", "+12025550142");
        Phone work = new Phone("work", "+12025550143");
        Person a = new Person("A", "Rudrakumar", "", List.of(mobile, work, mobile));
        Person b = new Person("B", "Rudra Shah", "", List.of(work));
        Person c = new Person("C", "Rudra", "", List.of());
        Person aka = new Person("A", a.display(), "Rudra", a.phones());
        for (String name : List.of("rudra", "rundra", "rudra kumar", "રુદ્ર", "रुद्र")) {
            check(a.matches(name));
            check(!a.exact(name));
        }
        check(b.matches("rudra") && !b.exact("rudra"));
        check(aka.exact("rudra"));
        check(!a.matches("ru"));
        check(!a.matches("mira"));
        check(new Book("1", List.of(a, b)).candidates("rudra").size() == 2);
        check(new Book("1", List.of(a, c)).candidates("rudra").size() == 2);
        check(new Book("1", List.of(aka, c)).candidates("rudra").size() == 2);
        check(new Book("1", List.of(aka, b)).candidates("rudra").size() == 2);
        check(new Book("1", List.of(c, new Person("D","Rudra","",List.of(mobile))))
            .candidates("rudra").size() == 2);
        check(new Book("1", List.of(new Person("X","Riya","",List.of(mobile)),
            new Person("Y","Ria","",List.of(work)))).candidates("riya").size() == 2);
        check(a.options(null).equals(List.of(mobile, work)));
        check(a.options("work").equals(List.of(work)));
        check(a.options("home").isEmpty());
        check(c.options(null).isEmpty());
        check(new Book("1", List.of(a,b)).shared(a,work));
        check(!new Book("1", List.of(a,b)).shared(a,mobile));
        check(choice("The second one", List.of("Rudra", "Mira")) == 1);
        check(choice("The second one", List.of("Rudra")) == -1);
        check(choice("Rudra", List.of("Rudra", "Rudra")) == -1);
        check(choice("one", List.of("Mira", "One")) == -1);
        check(choice("second", List.of("Second", "Mira")) == -1);
        check(choice("work", List.of("mobile", "work")) == 1);
        for (String unsafe : List.of("*123#", "112", "2025550142,7","0000;9999999",
                "2025550142&body=abc", "2025550142+12025550143", "+0123456789", "tel:5551234",
                "1234567890123456", "1234567\n"))
            check(number(unsafe) == null);
        check(number("+1 (202) 555-0142").equals(mobile.number()));

        Review original = new Review(UUID.randomUUID(), UUID.randomUUID(), "1", a, mobile,
            Action.SMS, "Call Mira", "fixture/Messages", 1, 100);
        Gate gate = new Gate();
        // Exercise every field in the record's binding, including token/session and handler identity.
        for (int i = 0; i < 10; i++) {
            Review changed = new Review(i == 0 ? UUID.randomUUID() : original.token(),
                i == 1 ? UUID.randomUUID() : original.session(), i == 2 ? "2" : "1",
                i == 3 ? aka : a, i == 4 ? work : mobile, i == 5 ? Action.DIAL : Action.SMS,
                i == 6 ? "changed" : original.body(), i == 7 ? "other/App" : original.handler(),
                i == 8 ? 0 : 1, i == 9 ? 101 : 100);
            gate.bind(original);
            check(!gate.tap(changed, 101, true));
            check(!gate.tap(original, 101, true));
        }
        for (long now : List.of(99L, 20100L, 20101L)) {
            gate.bind(original);
            check(!gate.tap(original, now, true));
        }
        gate.bind(original);
        check(!gate.tap(original, 101, false));
        gate.bind(original);
        gate.cancel();
        check(!gate.tap(original, 101, true));
        gate.bind(original);
        check(gate.tap(original, 20099, true));
        check(!gate.tap(original, 20099, true));
        System.out.println(checks + " synthetic checks passed");

        ArrayList<Person> people = new ArrayList<>();
        for (int i = 0; i < 4999; i++) people.add(new Person("P" + i, "Fixture " + i, "", List.of(work)));
        people.add(aka);
        Book large = new Book("2", people);
        long[] samples = new long[50];
        for (int i = -10; i < samples.length; i++) {
            long start = System.nanoTime();
            QuickCommand command = parse("Call Rudra", false);
            check(large.candidates(command.name()).equals(List.of(aka)) && !large.shared(aka, mobile));
            if (i >= 0) samples[i] = System.nanoTime() - start;
        }
        Arrays.sort(samples);
        System.out.println("JVM warm parse + lookup on 5000 synthetic people, p95 ms: " + samples[47] / 1e6);
    }
}
