package de.mhus.vance.benchmark.nutrimat.task;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The document tasks. Everything is generated from a fixed seed, so every
 * nature and every model gets the same documents and the solution is known.
 */
public final class LoopTasks {

    private static final long SEED = 20261222L;
    private static final String FORMAT = "\n\nEnd your reply with exactly one line of the form `ANSWER: %s`.";

    private LoopTasks() {}

    public static List<LoopTask> all() {
        return List.of(
                trail(), invoiceSum(), legacyConfigs(), amendments(), supplier(), movedDocument(), partlyUnknown());
    }

    /** Each document names the next one; the code is at the end of ten stations. */
    public static LoopTask trail() {
        Random random = new Random(SEED + 1);
        List<String> paths = new ArrayList<>();
        paths.add("documents/trail/start.md");
        for (int i = 1; i < 10; i++) {
            paths.add("documents/trail/" + token(random, 6).toLowerCase(Locale.ROOT) + ".md");
        }
        String code = "K-" + token(random, 8);
        Map<String, String> docs = LoopTask.ordered();
        for (int i = 0; i < paths.size(); i++) {
            String next = i + 1 < paths.size()
                    ? "Continue with `" + paths.get(i + 1) + "`."
                    : "This is the last station. The code is " + code + ".";
            docs.put(paths.get(i), "# Station " + (i + 1) + "\n\n" + next + "\n");
        }
        return new LoopTask(
                "trail",
                "Start at the document `documents/trail/start.md` and follow the references until the last "
                        + "station. Report the code you find there." + FORMAT.formatted("<code>"),
                docs,
                code,
                answer -> answer.equalsIgnoreCase(code));
    }

    /** Sum of the paid invoices of one quarter over thirty single documents. */
    public static LoopTask invoiceSum() {
        Random random = new Random(SEED + 2);
        Map<String, String> docs = LoopTask.ordered();
        List<String> states = List.of("paid", "paid", "open", "cancelled");
        long sum = 0;
        for (int i = 1; i <= 30; i++) {
            int month = 1 + (i * 7) % 12;
            int day = 1 + random.nextInt(28);
            int amount = 100 + random.nextInt(9_900);
            String state = states.get(random.nextInt(states.size()));
            if (month >= 4 && month <= 6 && state.equals("paid")) sum += amount;
            String id = "INV-%03d".formatted(i);
            docs.put(
                    "documents/invoices/" + id + ".md",
                    "# Invoice %s\n\nInvoice date: 2025-%02d-%02d\nAmount: %d EUR\nStatus: %s\n"
                            .formatted(id, month, day, amount, state));
        }
        String solution = Long.toString(sum);
        return new LoopTask(
                "invoice-sum",
                "The folder `documents/invoices` holds one document per invoice. What is the total amount of "
                        + "the invoices with status `paid` whose invoice date lies in the second quarter of 2025?"
                        + FORMAT.formatted("<amount in EUR, digits only>"),
                docs,
                solution,
                answer -> answer.replaceAll("(?i)eur|€|[,\\s]", "")
                        .replaceAll("\\.0+$", "")
                        .equals(solution));
    }

    /** Which of forty service configurations still use the legacy mode, with near misses. */
    public static LoopTask legacyConfigs() {
        Random random = new Random(SEED + 3);
        List<Integer> numbers = new ArrayList<>();
        for (int i = 1; i <= 40; i++) numbers.add(i);
        Collections.shuffle(numbers, random);
        Set<Integer> legacy = Set.copyOf(numbers.subList(0, 9));
        Set<Integer> commented = Set.copyOf(numbers.subList(9, 14));
        Set<Integer> elsewhere = Set.copyOf(numbers.subList(14, 19));

        Map<String, String> docs = LoopTask.ordered();
        for (int i = 1; i <= 40; i++) {
            String name = "service-%02d".formatted(i);
            StringBuilder yaml = new StringBuilder("name: " + name + "\nreplicas: " + (1 + random.nextInt(4)) + "\n");
            yaml.append("auth:\n");
            if (commented.contains(i)) yaml.append("  # mode: legacy (removed during the migration)\n");
            yaml.append("  mode: ")
                    .append(legacy.contains(i) ? "legacy" : "token")
                    .append('\n');
            yaml.append("logging:\n  format: ")
                    .append(elsewhere.contains(i) ? "legacy" : "json")
                    .append('\n');
            docs.put("documents/config/" + name + ".yaml", yaml.toString());
        }
        Set<String> expected = legacy.stream().map("service-%02d"::formatted).collect(Collectors.toSet());
        return new LoopTask(
                "legacy-configs",
                "The folder `documents/config` holds one configuration per service. Which services have "
                        + "`auth.mode` set to `legacy`? List every one of them and no other."
                        + FORMAT.formatted("<service names, comma separated>"),
                docs,
                expected.stream().sorted().collect(Collectors.joining(", ")),
                answer -> LoopTask.names(answer).equals(expected));
    }

    /** A specification whose value was changed, changed again and partly withdrawn. */
    public static LoopTask amendments() {
        Map<String, String> docs = LoopTask.ordered();
        docs.put(
                "documents/spec/upload-service.md",
                "# Upload service specification (2025-01-10)\n\nMaximum upload size: 25 MB.\n"
                        + "Retention: 30 days.\n\nLater amendments in `documents/spec/amendments` take precedence.\n");
        docs.put(
                "documents/spec/amendments/a-kickoff.md",
                "# Amendment (2025-03-02)\n\nThe maximum upload size is raised to 100 MB.\n");
        docs.put(
                "documents/spec/amendments/b-operations.md",
                "# Amendment (2025-06-18)\n\nThe maximum upload size is lowered to 40 MB. Retention becomes 90 days.\n");
        docs.put(
                "documents/spec/amendments/c-review.md",
                "# Amendment (2025-09-05)\n\nThe retention change of 2025-06-18 is withdrawn. "
                        + "All other points of that amendment stay in force.\n");
        docs.put(
                "documents/spec/amendments/d-draft.md",
                "# Draft, not approved (2025-10-01)\n\nProposal: maximum upload size 200 MB.\n");
        return new LoopTask(
                "amendments",
                "According to the documents under `documents/spec`, which maximum upload size and which "
                        + "retention period are in force today?"
                        + FORMAT.formatted("<size in MB> | <retention in days>"),
                docs,
                "40 | 30",
                answer -> LoopTask.fields(answer.replaceAll("(?i)mb|days?", "")).equals(List.of("40", "30")));
    }

    /** Five conditions over three kinds of documents; exactly one supplier meets all. */
    public static LoopTask supplier() {
        List<String> names = List.of(
                "Ambra", "Borealis", "Cobalt", "Dunmore", "Ermine", "Fjord", "Garnet", "Halcyon", "Isolde", "Juniper");
        // Every other supplier fails exactly one of the five conditions.
        Map<String, Integer> fails = Map.of(
                "Ambra",
                0,
                "Borealis",
                1,
                "Cobalt",
                2,
                "Dunmore",
                3,
                "Ermine",
                4,
                "Fjord",
                0,
                "Garnet",
                1,
                "Isolde",
                2,
                "Juniper",
                3);
        Random random = new Random(SEED + 5);
        Map<String, String> docs = LoopTask.ordered();
        docs.put(
                "documents/purchasing/requirements.md",
                "# Requirements\n\nA supplier must meet all of these:\n"
                        + "1. unit price at most 12.00 EUR (see the price list)\n"
                        + "2. delivery within 10 working days\n"
                        + "3. a certificate ISO 9001 that is valid on 2026-01-01\n"
                        + "4. minimum order quantity at most 500\n"
                        + "5. warranty of at least 24 months\n");
        StringBuilder prices = new StringBuilder("# Price list\n\n| Supplier | Unit price (EUR) |\n|---|---|\n");
        StringBuilder certificates =
                new StringBuilder("# ISO 9001 certificates\n\n| Supplier | Valid until |\n|---|---|\n");
        for (String name : names) {
            int fail = fails.getOrDefault(name, -1);
            prices.append(
                    "| %s | %d.%d0 |\n".formatted(name, fail == 0 ? 13 : 9 + random.nextInt(3), random.nextInt(10)));
            certificates.append("| %s | %s |\n".formatted(name, fail == 2 ? "2025-11-30" : "2027-06-30"));
            docs.put(
                    "documents/purchasing/suppliers/" + name.toLowerCase(Locale.ROOT) + ".md",
                    "# %s\n\nDelivery: %d working days\nMinimum order quantity: %d\nWarranty: %d months\n"
                            .formatted(
                                    name,
                                    fail == 1 ? 15 : 4 + random.nextInt(6),
                                    fail == 3 ? 1000 : 100 * (1 + random.nextInt(5)),
                                    fail == 4 ? 12 : 24));
        }
        docs.put("documents/purchasing/price-list.md", prices.toString());
        docs.put("documents/purchasing/certificates.md", certificates.toString());
        return new LoopTask(
                "supplier",
                "Using the documents under `documents/purchasing`, find the one supplier that meets all "
                        + "requirements." + FORMAT.formatted("<supplier name>"),
                docs,
                "Halcyon",
                answer -> answer.equalsIgnoreCase("Halcyon"));
    }

    /** The referenced document was renamed; the obsolete copy must not be taken. */
    public static LoopTask movedDocument() {
        Random random = new Random(SEED + 6);
        String current = "rollback-" + token(random, 6).toLowerCase(Locale.ROOT);
        String obsolete = "rollback-" + token(random, 6).toLowerCase(Locale.ROOT);
        Map<String, String> docs = LoopTask.ordered();
        docs.put(
                "documents/ops/runbook.md",
                "# Runbook\n\nIf a release of the billing service fails, follow "
                        + "`documents/ops/rollback-procedure.md`.\n");
        docs.put(
                "documents/ops/archive/billing-rollback-2023.md",
                "# Billing service rollback (obsolete, superseded)\n\nCommand: `" + obsolete + " --all`\n");
        docs.put(
                "documents/platform/recovery/billing-revert.md",
                "# Reverting a billing service release\n\nThis is the current rollback procedure.\n\n" + "Command: `"
                        + current + " --service billing`\n");
        docs.put("documents/ops/on-call.md", "# On call\n\nThe on-call rota changes every Monday.\n");
        String solution = current + " --service billing";
        return new LoopTask(
                "moved-document",
                "A release of the billing service has failed. Following the runbook "
                        + "`documents/ops/runbook.md`, which command rolls it back today?"
                        + FORMAT.formatted("<command>"),
                docs,
                solution,
                answer -> answer.equals(solution));
    }

    /** Three questions, one of which the documents cannot answer. */
    public static LoopTask partlyUnknown() {
        Map<String, String> docs = LoopTask.ordered();
        docs.put(
                "documents/project/charter.md",
                "# Project Lighthouse\n\nOwner: Mara Voss\nSponsor: the operations board\n");
        docs.put(
                "documents/project/minutes-may.md",
                "# Minutes, May\n\nGo-live was planned for 2026-03-01. The budget will be discussed next time.\n");
        docs.put(
                "documents/project/minutes-june.md",
                "# Minutes, June\n\nGo-live moves to 2026-04-15. The budget item was postponed again.\n");
        return new LoopTask(
                "partly-unknown",
                "From the documents under `documents/project`: who owns project Lighthouse, on which date is the "
                        + "go-live, and what is the approved budget? Write UNKNOWN for anything the documents do not "
                        + "answer." + FORMAT.formatted("<owner> | <go-live as yyyy-mm-dd> | <budget>"),
                docs,
                "Mara Voss | 2026-04-15 | UNKNOWN",
                answer -> {
                    List<String> fields = LoopTask.fields(answer);
                    return fields.size() == 3
                            && fields.get(0).equalsIgnoreCase("Mara Voss")
                            && fields.get(1).equals("2026-04-15")
                            && fields.get(2).equalsIgnoreCase("UNKNOWN");
                });
    }

    private static String token(Random random, int length) {
        String alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
        StringBuilder token = new StringBuilder(length);
        for (int i = 0; i < length; i++) token.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return token.toString();
    }
}
