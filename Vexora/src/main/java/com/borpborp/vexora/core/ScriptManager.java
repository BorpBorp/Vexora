package com.borpborp.vexora.core;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.bukkit.Bukkit;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import com.borpborp.vexora.analysis.AnalyzedScript;
import com.borpborp.vexora.analysis.Analyzer;
import com.borpborp.vexora.analysis.Diagnostic;
import com.borpborp.vexora.analysis.EventRegistry;
import com.borpborp.vexora.analysis.JavaInterop;
import com.borpborp.vexora.core.AST.Script;
import com.borpborp.vexora.core.AST.ScriptEventHandler;
import com.borpborp.vexora.storage.ScriptStorage;

public class ScriptManager {
    File scriptFolder;
    Plugin plugin;
    String fileName;
    private Map<String, Listener> loaded = new HashMap<>();
    private final Map<String, String> owners = new HashMap<>();
    private int loadCounter;

    public ScriptManager(JavaPlugin plugin, File scriptFolder) {
        this.plugin = plugin;
        this.scriptFolder = scriptFolder;
    }

    public boolean loadScript(String scriptName) throws IOException {
        fileName = scriptName;
        Path path = Paths.get(scriptFolder.getPath() + "/" + scriptName);
        String scriptContents = Files.readString(path);
        Script parsedScript = null;

        try {
            List<Lexer.Token> tokens = new Lexer(scriptContents).tokenize();
            parsedScript = new Parser(scriptName, tokens).parseScript();
        } catch (IllegalStateException | Parser.ParseException e) {
            plugin.getLogger().info("ERROR " + scriptName + ": " + e.toString());
            return false;
        }

        AnalyzedScript analyzedScript = new Analyzer(new EventRegistry(), new JavaInterop()).analyze(parsedScript);

        if (analyzedScript.hasErrors()) {
            for (Diagnostic error : analyzedScript.diagnostics()) {
                plugin.getLogger().info("ERROR " + scriptName + ": " + error.message());
            }
            return false;
        }

        String safeName = scriptName.replace(".vex", "").replaceAll("[^A-Za-z0-9_]", "_");

        Listener listener = new Listener() {};
        String owner = scriptName + "#" + (++loadCounter);
        
        try {
            CodeGen generator = new CodeGen(analyzedScript, "vexora/scripts/" + safeName);
            byte[] bytes = generator.generate();
            ScriptLoader loader = new ScriptLoader(getClass().getClassLoader());
            generator.structClasses().forEach((internal, data) -> loader.add(internal.replace('/', '.'), data));
            Class<?> cls = loader.define("vexora.scripts." + safeName, bytes);

            cls.getField("$plugin").set(null, plugin);
            cls.getField("$owner").set(null, owner);
            cls.getField("$storage").set(null, new ScriptStorage());
            cls.getMethod("$init").invoke(null);

            for (int i = 0; i < analyzedScript.script().handlers().size(); i++) {
                ScriptEventHandler handler = analyzedScript.script().handlers().get(i);

                final Class<? extends Event> eventClass = analyzedScript.events().get(handler).asSubclass(Event.class);
                final Method method = cls.getMethod("$handler" + i, eventClass);

                Bukkit.getPluginManager().registerEvent(eventClass, listener, EventPriority.NORMAL, (l, event) -> {
                    if (!eventClass.isInstance(event)) return;
                    try {
                        method.invoke(null, event);
                    } catch (Throwable t) {
                        Throwable cause = t instanceof java.lang.reflect.InvocationTargetException wrapped && wrapped.getCause() != null ? wrapped.getCause() : t;
                        plugin.getLogger().warning("[Vexora] " + scriptName + ": " + cause);
                    }
                }, plugin);
            }

            Listener old = loaded.put(scriptName, listener);
            if (old != null) HandlerList.unregisterAll(old);
            String oldOwner = owners.put(scriptName, owner);
            if (oldOwner != null) ScriptTasks.cancelAll(oldOwner);
            return true;
        } catch (Throwable e) {
            HandlerList.unregisterAll(listener);
            ScriptTasks.cancelAll(owner);
            plugin.getLogger().log(java.util.logging.Level.WARNING, "ERROR " + scriptName, e);
            return false;
        }
    }

    public boolean reloadScript(String scriptName) throws IOException {
        return loadScript(scriptName);
    }

    public boolean unloadScript(String scriptName) {
        String owner = owners.remove(scriptName);
        if (owner != null) ScriptTasks.cancelAll(owner);
        Listener listener = loaded.remove(scriptName);
        if (listener == null) return false;
        HandlerList.unregisterAll(listener);
        return true;
    }

    public File getScriptsFolder() {
        return scriptFolder;
    }

    public java.util.Set<String> getLoadedScripts() {
        return java.util.Set.copyOf(loaded.keySet());
    }
}
