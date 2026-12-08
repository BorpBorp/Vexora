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

public class ScriptManager {
    File scriptFolder;
    Plugin plugin;
    String fileName;
    private Map<String, Listener> loaded = new HashMap<>();

    public ScriptManager(JavaPlugin plugin, File scriptFolder) {
        this.plugin = plugin;
        this.scriptFolder = scriptFolder;
    }

    public void loadScript(String scriptName) throws IOException {
        fileName = scriptName;
        Path path = Paths.get(scriptFolder.getPath() + "/" + scriptName);
        String scriptContents = Files.readString(path);
        Script parsedScript = null;

        try {
            List<Lexer.Token> tokens = new Lexer(scriptContents).tokenize();
            parsedScript = new Parser(scriptName, tokens).parseScript();
        } catch (IllegalStateException | Parser.ParseException e) {
            plugin.getLogger().info("ERROR " + scriptName + ": " + e.toString());
            return;
        }

        AnalyzedScript analyzedScript = new Analyzer(new EventRegistry(), new JavaInterop()).analyze(parsedScript);

        if (analyzedScript.hasErrors()) {
            for (Diagnostic error : analyzedScript.diagnostics()) {
                plugin.getLogger().info("ERROR " + scriptName + ": " + error.message());
            }
            return;
        }

        String safeName = scriptName.replace(".vex", "").replaceAll("[^A-Za-z0-9_]", "_");
        
        try {
            byte[] bytes = new CodeGen(analyzedScript, "vexora/scripts/" + safeName).generate();
            Class<?> cls = new ScriptLoader(getClass().getClassLoader()).define("vexora.scripts." + safeName, bytes);

            cls.getField("$plugin").set(null, plugin);
            cls.getMethod("$init").invoke(null);

            Listener listener = new Listener() {};

            for (int i = 0; i < analyzedScript.script().handlers().size(); i++) {
                ScriptEventHandler handler = analyzedScript.script().handlers().get(i);

                final Class<? extends Event> eventClass = analyzedScript.events().get(handler).asSubclass(Event.class);
                final Method method = cls.getMethod("$handler" + i, eventClass);

                Bukkit.getPluginManager().registerEvent(eventClass, listener, EventPriority.NORMAL, (l, event) -> {
                    if (!eventClass.isInstance(event)) return;
                    try {
                        method.invoke(null, event);
                    } catch (Throwable t) {
                        plugin.getLogger().warning("[Vexora] " + scriptName + ": " + t);
                    }
                }, plugin);
            }

        } catch (Throwable e) {
            plugin.getLogger().log(java.util.logging.Level.WARNING, "ERROR " + scriptName, e);
            return;
        }
    }

    public File getScriptsFolder() {
        return scriptFolder;
    }
}
