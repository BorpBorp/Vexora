package com.borpborp.vexora.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;

public class ScriptTasks {
    private static final Map<String, List<BukkitTask>> tasks = new ConcurrentHashMap<>();

    private ScriptTasks() {}

    public static void track(BukkitTask task, String owner) {
        BukkitScheduler scheduler = Bukkit.getScheduler();
        List<BukkitTask> list = tasks.computeIfAbsent(owner, k -> new ArrayList<>());
        list.removeIf(t -> !scheduler.isQueued(t.getTaskId()) && !scheduler.isCurrentlyRunning(t.getTaskId()));
        list.add(task);
    }

    public static int cancelAll(String owner) {
        List<BukkitTask> list = tasks.remove(owner);
        if (list == null) return 0;
        BukkitScheduler scheduler = Bukkit.getScheduler();
        int cancelled = 0;

        for (BukkitTask task : list) {
            if (!task.isCancelled() && scheduler.isQueued(task.getTaskId())) {
                task.cancel();
                cancelled++;
            }
        }
        
        return cancelled;
    }
}
