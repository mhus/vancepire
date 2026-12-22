package de.mhus.vance.benchmark.nutrimat.task;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The tasks are only worth something if they are solvable from their documents
 * and the check accepts exactly the right answer. No model involved.
 */
class LoopTasksTest {

    @Test
    void everyTaskAcceptsItsSolution_andRejectsTheRest() {
        assertThat(LoopTasks.all()).hasSize(7).allSatisfy(task -> {
            assertThat(task.check("Work done.\n\nANSWER: " + task.solution()).solved())
                    .isTrue();
            assertThat(task.check("**ANSWER:** `" + task.solution() + "`").solved())
                    .isTrue();
            assertThat(task.check("ANSWER: something else").solved()).isFalse();
            assertThat(task.check(task.solution()).solved()).isFalse();
            assertThat(task.order()).contains("ANSWER: ");
        });
    }

    @Test
    void generationIsDeterministic() {
        assertThat(LoopTasks.all().stream().map(LoopTask::documents).toList())
                .isEqualTo(LoopTasks.all().stream().map(LoopTask::documents).toList());
    }

    @Test
    void trail_leadsThroughAllStationsToTheSolution() {
        LoopTask task = LoopTasks.trail();
        String path = "documents/trail/start.md";
        int stations = 1;
        Matcher next;
        while ((next = Pattern.compile("Continue with `([^`]+)`")
                        .matcher(task.documents().get(path)))
                .find()) {
            path = next.group(1);
            stations++;
        }
        assertThat(stations).isEqualTo(10);
        assertThat(task.documents().get(path)).contains("The code is " + task.solution() + ".");
    }

    @Test
    void invoiceSum_followsFromTheDocuments() {
        LoopTask task = LoopTasks.invoiceSum();
        Pattern invoice = Pattern.compile("Invoice date: 2025-(\\d\\d)-\\d\\d\nAmount: (\\d+) EUR\nStatus: paid\n");
        long sum = 0;
        for (String content : task.documents().values()) {
            Matcher matcher = invoice.matcher(content);
            if (matcher.find() && List.of("04", "05", "06").contains(matcher.group(1))) {
                sum += Long.parseLong(matcher.group(2));
            }
        }
        assertThat(sum).isPositive().isEqualTo(Long.parseLong(task.solution()));
    }

    @Test
    void legacyConfigs_followFromTheDocuments_withNearMisses() {
        LoopTask task = LoopTasks.legacyConfigs();
        List<String> matches = task.documents().values().stream()
                .filter(yaml -> yaml.contains("\n  mode: legacy\n"))
                .map(yaml -> yaml.substring("name: ".length(), yaml.indexOf('\n')))
                .sorted()
                .toList();
        assertThat(matches)
                .hasSize(9)
                .containsExactlyElementsOf(List.of(task.solution().split(", ")));
        assertThat(task.documents().values())
                .filteredOn(yaml -> yaml.contains("legacy"))
                .hasSize(19);
    }

    @Test
    void supplier_isTheOnlyOneMeetingAllConditions() {
        LoopTask task = LoopTasks.supplier();
        String prices = task.documents().get("documents/purchasing/price-list.md");
        String certificates = task.documents().get("documents/purchasing/certificates.md");
        Pattern sheet = Pattern.compile(
                "# (\\w+)\n\nDelivery: (\\d+) working days\nMinimum order quantity: (\\d+)\nWarranty: (\\d+) months\n");

        List<String> fitting = task.documents().values().stream()
                .map(sheet::matcher)
                .filter(Matcher::matches)
                .filter(m -> {
                    Matcher price = Pattern.compile("\\| " + m.group(1) + " \\| ([\\d.]+) \\|")
                            .matcher(prices);
                    return price.find()
                            && Double.parseDouble(price.group(1)) <= 12.0
                            && Integer.parseInt(m.group(2)) <= 10
                            && certificates.contains("| " + m.group(1) + " | 2027")
                            && Integer.parseInt(m.group(3)) <= 500
                            && Integer.parseInt(m.group(4)) >= 24;
                })
                .map(m -> m.group(1))
                .toList();

        assertThat(fitting).containsExactly(task.solution());
    }
}
