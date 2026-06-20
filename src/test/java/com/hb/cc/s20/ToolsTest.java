package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins the tool spec + handler map shape for s16.
 *
 * <p>Carried from s13: 11 specs (3 file/shell + 5 task + 3 cron).
 * The bash spec gains a {@code run_in_background} param (s13).
 * Three new cron specs (s14): schedule_cron, list_crons, cancel_cron.
 * Three new team specs (s15): spawn_teammate, send_message, check_inbox.
 * Three new protocol specs (s16): request_shutdown, request_plan, review_plan.
 */
class ToolsTest {

    private static final Path WORKDIR = Path.of("/tmp");

    private static List<String> specNames() {
        java.util.List<String> names = new java.util.ArrayList<>();
        names.addAll(Tools.specifications().stream().map(ToolSpecification::name).toList());
        names.addAll(TaskTools.specifications().stream().map(ToolSpecification::name).toList());
        names.addAll(Tools.cronSpecifications().stream().map(ToolSpecification::name).toList());
        names.addAll(TeamTools.specifications().stream().map(ToolSpecification::name).toList());
        names.addAll(ProtocolTools.specifications().stream().map(ToolSpecification::name).toList());
        return names;
    }

    // -- spec list (carried from s13) --

    @Test
    void specifications_returnsNineBaseTools() {
        // s20: bash, read_file, write_file, edit_file, glob, compact,
        // todo_write, load_skill, task = 9
        List<ToolSpecification> specs = Tools.specifications();
        assertEquals(9, specs.size());
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("bash")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("read_file")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("write_file")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("edit_file")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("glob")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("compact")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("todo_write")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("load_skill")));
        assertTrue(specs.stream().anyMatch(s -> s.name().equals("task")));
    }

    @Test
    void bashSpec_includesRunInBackgroundParameter() {
        ToolSpecification bash = Tools.specifications().stream()
                .filter(s -> s.name().equals("bash"))
                .findFirst().orElseThrow();
        assertNotNull(bash.parameters());
        assertTrue(bash.parameters().properties().containsKey("command"));
        assertTrue(bash.parameters().properties().containsKey("run_in_background"));
    }

    // -- handlers (carried from s13) --

    @Test
    void handlers_returnsBaseNineHandlers() {
        // s20: 9 tools (matching specifications)
        Map<String, ToolHandler> h = Tools.handlers(WORKDIR);
        assertEquals(9, h.size());
        assertTrue(h.containsKey("bash"));
        assertTrue(h.containsKey("read_file"));
        assertTrue(h.containsKey("write_file"));
        assertTrue(h.containsKey("edit_file"));
        assertTrue(h.containsKey("glob"));
    }

    @Test
    void runBash_executesSimpleCommand() {
        String out = Tools.runBash(WORKDIR, "echo hi");
        assertEquals("hi", out);
    }

    @Test
    void runRead_returnsFileContents() throws Exception {
        java.nio.file.Files.writeString(WORKDIR.resolve("a.txt"), "alpha\nbeta");
        String out = Tools.runRead(WORKDIR, "a.txt", null);
        assertEquals("alpha\nbeta", out);
    }

    @Test
    void runWrite_createsFileAndReportsSize() {
        String out = Tools.runWrite(WORKDIR, "b.txt", "hello");
        assertTrue(out.contains("5 bytes"), "expected '5 bytes' in: " + out);
    }

    // -- new s14 spec: schedule_cron --

    @Test
    void scheduleCronSpec_hasCronAndPromptRequired() {
        ToolSpecification spec = Tools.cronSpecifications().stream()
                .filter(s -> s.name().equals("schedule_cron"))
                .findFirst().orElseThrow();
        assertNotNull(spec.parameters());
        List<String> required = spec.parameters().required();
        assertTrue(required.contains("cron"));
        assertTrue(required.contains("prompt"));
        assertTrue(spec.parameters().properties().containsKey("recurring"));
        assertTrue(spec.parameters().properties().containsKey("durable"));
    }

    @Test
    void scheduleCronSpec_fullNameList() {
        assertTrue(specNames().contains("schedule_cron"));
    }

    // -- new s14 spec: list_crons --

    @Test
    void listCronsSpec_hasNoRequiredFields() {
        ToolSpecification spec = Tools.cronSpecifications().stream()
                .filter(s -> s.name().equals("list_crons"))
                .findFirst().orElseThrow();
        List<String> required = spec.parameters().required();
        assertTrue(required.isEmpty() || required == null,
                "expected no required fields, got: " + required);
    }

    // -- new s14 spec: cancel_cron --

    @Test
    void cancelCronSpec_requiresJobId() {
        ToolSpecification spec = Tools.cronSpecifications().stream()
                .filter(s -> s.name().equals("cancel_cron"))
                .findFirst().orElseThrow();
        List<String> required = spec.parameters().required();
        assertTrue(required.contains("job_id"));
    }

    // -- tool count check --

    @Test
    void specifications_containsAllSeventeenExpectedToolNames() {
        // 3 file/shell + 5 task + 3 cron + 3 team + 3 protocol = 17
        assertTrue(specNames().containsAll(List.of(
                "bash", "read_file", "write_file",
                "create_task", "list_tasks", "get_task", "claim_task", "complete_task",
                "schedule_cron", "list_crons", "cancel_cron",
                "spawn_teammate", "send_message", "check_inbox",
                "request_shutdown", "request_plan", "review_plan"
        )));
    }
}
