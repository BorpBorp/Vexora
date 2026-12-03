package com.borpborp.vexora;

import java.io.File;
import java.util.List;

import org.bukkit.plugin.java.JavaPlugin;

import com.borpborp.vexora.core.Lexer;

public class Vexora extends JavaPlugin {
    File pluginFolder;
    
    @Override
    public void onEnable() {
        pluginFolder = this.getDataFolder();

        new File(pluginFolder, "scripts");

        String sample = """
            -- single-line comment
            --[[ multi-line
                comment ]]
            on PlayerJoinEvent(event)
                local int count = 42
                local double ratio = 1.5
                local float speed = 0.25f
                local bool active = true
                local msg = "Hi ${event.getPlayer().getName()}!\\nLine2"
                event.getPlayer().sendMessage(msg)
            end
        """;

        List<Lexer.Token> tokens = new Lexer(sample).tokenize();
        getLogger().info("Lexer produced " + tokens.size() + " tokens; last=" + tokens.getLast().type());
    }

    @Override
    public void onDisable() {
    }
    
}