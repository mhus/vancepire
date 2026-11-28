#!/usr/bin/env python3
"""Z0 German sample: same intent-choice over German vs. English texts."""
import json, sys
import spike

INTENTS = {
    "refund": "The customer asks for money back.",
    "duplicate_charge": "The customer reports being charged more than once.",
    "shipping_delay": "The order has not arrived or is late.",
    "damaged_item": "The delivered item is broken or defective.",
    "account_access": "The customer cannot log in or access the account.",
    "cancel_subscription": "The customer wants to end a subscription or contract.",
    "other": "None of the above.",
}

# (expected, german, english)
SAMPLES = [
    ("refund", "Ich hätte gerne mein Geld zurück, das Produkt gefällt mir nicht.", "I would like my money back, I don't like the product."),
    ("duplicate_charge", "Auf meiner Kreditkartenabrechnung steht die Bestellung zweimal.", "My credit card statement shows the order twice."),
    ("shipping_delay", "Meine Bestellung ist seit zwei Wochen unterwegs und immer noch nicht da.", "My order has been in transit for two weeks and still hasn't arrived."),
    ("damaged_item", "Der Bildschirm war beim Auspacken schon gesprungen.", "The screen was already cracked when I unpacked it."),
    ("account_access", "Ich komme nicht mehr in mein Konto, das Passwort wird nicht akzeptiert.", "I can't get into my account anymore, the password isn't accepted."),
    ("cancel_subscription", "Bitte kündigen Sie mein Abo zum nächstmöglichen Termin.", "Please cancel my subscription at the earliest possible date."),
    ("other", "Haben Sie auch Filialen in Österreich?", "Do you also have stores in Austria?"),
    ("refund", "Die Rücksendung ist bei Ihnen angekommen, wann bekomme ich die Erstattung?", "The return has arrived at your place, when will I get the refund?"),
    ("duplicate_charge", "Sie haben mir den Betrag doppelt abgebucht.", "You debited the amount from me twice."),
    ("shipping_delay", "Laut Sendungsverfolgung hängt das Paket seit Tagen im Verteilzentrum.", "According to tracking, the parcel has been stuck in the distribution center for days."),
    ("damaged_item", "Das Gerät lässt sich nicht einschalten, obwohl es neu ist.", "The device won't turn on even though it's new."),
    ("account_access", "Die Zwei-Faktor-SMS kommt nicht an, ich kann mich nicht anmelden.", "The two-factor SMS doesn't arrive, I can't sign in."),
    ("cancel_subscription", "Ich möchte meinen Vertrag nicht verlängern.", "I don't want to renew my contract."),
    ("other", "Wie lange gilt die Garantie auf Ersatzteile?", "How long is the warranty on spare parts?"),
    ("refund", "Gebt mir einfach die Kohle zurück, ich hab keinen Bock mehr.", "Just give me the cash back, I'm fed up."),
    ("duplicate_charge", "Zweimal 49,99 € für eine einzige Bestellung – das kann nicht stimmen.", "Two times €49.99 for a single order – that can't be right."),
    ("shipping_delay", "Wo bleibt meine Lieferung? Versprochen war Dienstag.", "Where is my delivery? Tuesday was promised."),
    ("damaged_item", "Im Karton lagen nur Scherben.", "There were only shards in the box."),
    ("account_access", "Mein Account ist gesperrt worden, warum?", "My account has been locked, why?"),
    ("cancel_subscription", "Kündigung zum Monatsende, bitte bestätigen.", "Cancellation at the end of the month, please confirm."),
]


def decide(target, text):
    url, model, auth = spike.TARGETS[target]
    body = {"model": model, "state": {"message": text},
            "questions": {"intent": {"type": "choice",
                                     "instructions": "Which intent best matches the customer `message`?",
                                     "criteria": INTENTS}}}
    r = spike.post(url, body, auth)
    if r["status"] != 200:
        return None, None, r["ms"], r["body"]
    a = r["body"]["answers"]["intent"]
    return a["choice"], a.get("confidence"), r["ms"], None


def main(target):
    rows = []
    hit_de = hit_en = agree = 0
    for exp, de, en in SAMPLES:
        cde, kde, msde, errde = decide(target, de)
        cen, ken, msen, erren = decide(target, en)
        if errde or erren:
            print("ERROR", errde or erren)
            return
        hit_de += cde == exp
        hit_en += cen == exp
        agree += cde == cen
        rows.append((exp, cde, kde, cen, ken, msde, msen))
        print(f"{exp:20} de={cde:20} {kde:.2f}  en={cen:20} {ken:.2f}  {msde}/{msen}ms")
    n = len(SAMPLES)
    avg = lambda i: sum(r[i] for r in rows) / n
    print(f"\n{target}: de {hit_de}/{n}  en {hit_en}/{n}  agree {agree}/{n}  "
          f"conf de {avg(2):.2f} en {avg(4):.2f}  ms de {avg(5):.0f} en {avg(6):.0f}")
    json.dump(rows, open(f"out/german-{target}.json", "w"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main(sys.argv[1])
