package com.hb.cc.springai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * File-persisted task graph stored under {@code <workdir>/.tasks/}.
 */
public final class TaskStore {

    private final Path tasksDir;
    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public TaskStore(Path workdir) throws IOException {
        this.tasksDir = workdir.resolve(".tasks");
        Files.createDirectories(tasksDir);
    }

    public Path tasksDir() { return tasksDir; }

    public Task create(String subject, String description, List<String> blockedBy) throws IOException {
        String id = generateId();
        Task task = new Task(id, subject, description, Task.Status.PENDING, null,
                blockedBy != null ? List.copyOf(blockedBy) : List.of(), null);
        save(task);
        return task;
    }

    public void save(Task task) throws IOException {
        mapper.writeValue(tasksDir.resolve(task.id() + ".json").toFile(), task);
    }

    public Task load(String taskId) throws IOException {
        return mapper.readValue(tasksDir.resolve(taskId + ".json").toFile(), Task.class);
    }

    public List<Task> list() throws IOException {
        List<Task> out = new ArrayList<>();
        try (var stream = Files.list(tasksDir)) {
            var paths = stream
                    .filter(p -> p.getFileName().toString().startsWith("task_"))
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted().toList();
            for (Path p : paths) {
                String id = p.getFileName().toString().replace(".json", "");
                out.add(load(id));
            }
        }
        return out;
    }

    public boolean canStart(String taskId) throws IOException {
        Task task = load(taskId);
        for (String depId : task.blockedBy()) {
            Path depFile = tasksDir.resolve(depId + ".json");
            if (!Files.exists(depFile)) return false;
            if (load(depId).status() != Task.Status.COMPLETED) return false;
        }
        return true;
    }

    public String claim(String taskId, String owner) throws IOException {
        Task task = load(taskId);
        if (task.status() != Task.Status.PENDING) {
            return "Task " + taskId + " is " + task.status().name().toLowerCase() + ", cannot claim";
        }
        if (task.owner() != null && !task.owner().isBlank() && !task.owner().equals(owner)) {
            return "Task " + taskId + " already owned by " + task.owner();
        }
        if (!canStart(taskId)) {
            List<String> blocking = new ArrayList<>();
            for (String depId : task.blockedBy()) {
                Path depFile = tasksDir.resolve(depId + ".json");
                if (!Files.exists(depFile)) {
                    blocking.add(depId);
                } else if (load(depId).status() != Task.Status.COMPLETED) {
                    blocking.add(depId);
                }
            }
            return "Blocked by: " + blocking;
        }
        Task updated = new Task(task.id(), task.subject(), task.description(),
                Task.Status.IN_PROGRESS, owner, task.blockedBy(), task.worktree());
        save(updated);
        return "Claimed " + taskId + " (" + task.subject() + ")";
    }

    public String complete(String taskId) throws IOException {
        Task task = load(taskId);
        if (task.status() != Task.Status.IN_PROGRESS) {
            return "Task " + taskId + " is " + task.status().name().toLowerCase() + ", cannot complete";
        }
        Task updated = new Task(task.id(), task.subject(), task.description(),
                Task.Status.COMPLETED, task.owner(), task.blockedBy(), task.worktree());
        save(updated);
        List<String> unblocked = new ArrayList<>();
        for (Task t : list()) {
            if (t.status() == Task.Status.PENDING && !t.blockedBy().isEmpty() && canStart(t.id())) {
                unblocked.add(t.subject());
            }
        }
        String msg = "Completed " + taskId + " (" + task.subject() + ")";
        if (!unblocked.isEmpty()) msg += "\nUnblocked: " + String.join(", ", unblocked);
        return msg;
    }

    public void bindTaskToWorktree(String taskId, String worktreeName) throws IOException {
        Task task = load(taskId);
        Task updated = new Task(task.id(), task.subject(), task.description(),
                task.status(), task.owner(), task.blockedBy(), worktreeName);
        save(updated);
    }

    public void clearWorktree(String taskId) throws IOException {
        Task task = load(taskId);
        Task updated = new Task(task.id(), task.subject(), task.description(),
                task.status(), task.owner(), task.blockedBy(), null);
        save(updated);
    }

    public List<Task> scanUnclaimed() throws IOException {
        List<Task> out = new ArrayList<>();
        for (Task t : list()) {
            if (t.status() != Task.Status.PENDING) continue;
            if (t.owner() != null && !t.owner().isBlank()) continue;
            if (!canStart(t.id())) continue;
            out.add(t);
        }
        return out;
    }

    private Path taskFile(String taskId) {
        return tasksDir.resolve(taskId + ".json");
    }

    private static String generateId() {
        long ts = System.currentTimeMillis();
        int rand = ThreadLocalRandom.current().nextInt(10_000);
        return String.format("task_%d_%04d", ts, rand);
    }
}
