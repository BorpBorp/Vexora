package com.borpborp.vexora;

import java.io.File;
import java.util.List;

import org.bukkit.plugin.java.JavaPlugin;

import com.borpborp.vexora.analysis.AnalyzerSelfTest;
import com.borpborp.vexora.core.Lexer;
import com.borpborp.vexora.core.Parser;
import com.borpborp.vexora.core.AST.Script;

public class Vexora extends JavaPlugin {
    File pluginFolder;
    
    @Override
    public void onEnable() {
        pluginFolder = this.getDataFolder();

        new File(pluginFolder, "scripts");

        String sample = """
            local blocksBroken: int = 0

            function isStaff(string? name): bool {
                return name is "Notch" or name is "jeb_"
            }

            function welcome(string name): string
                return "Welcome to the server, ${name}!"
            end

            on playerJoin(event) {
                local name: string = event.player.name
                event.player.sendMessage(welcome(name))
                if isStaff(name) then
                    server.broadcast("Staff ${name} joined (${server.onlinePlayers.size() + 1} online, staff check: ${isStaff("x")})") // Someone joined :O
                end
            }

            on blockBreak(event)
                blocksBroken = blocksBroken + 1
                if event.block.type is "DIAMOND_ORE" {
                    event.cancelled = true
                    event.player.sendMessage("Nope, ${blocksBroken} blocks broken so far")
                } else if blocksBroken >= 100 {
                    server.broadcast("${event.player.name} broke ${blocksBroken} blocks!")
                } else {
                    return
                }
            end

            on playerQuit { server.broadcast("someone left") }
        """;

        getLogger().info("=== valid script ===");
        List<Lexer.Token> tokens = new Lexer(sample).tokenize();
        Script parsedScript = new Parser("test", tokens).parseScript();

        getLogger().info("Script: " + parsedScript.name());
        getLogger().info("Top-level stmts: " + parsedScript.topLevel().size());

        for (var fn : parsedScript.functions()) {
            getLogger().info("Fn: " + fn.name() + " (params=" + fn.parameters().size() + ", body=" + fn.functionBody().size() + ")");
        }

        for (var h : parsedScript.handlers()) {
            getLogger().info("On " + h.eventName() + "(" + h.paramName() + ") @ line " + h.line() + " -> " + h.body().size() + " stmts");
            for (var s : h.body()) {
                getLogger().info("  [" + s.line() + "] " + s.getClass().getSimpleName() + ": " + s);
            }
        }

        new AnalyzerSelfTest(getLogger()).run();
    }

    @Override
    public void onDisable() {
    }
    
}