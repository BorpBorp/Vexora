package com.borpborp.vexora;

import java.io.File;

import org.bukkit.plugin.java.JavaPlugin;

import com.borpborp.vexora.core.ScriptManager;

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;

public class Vexora extends JavaPlugin {
    File pluginFolder;
    File scriptsFolder;
    JavaPlugin plugin;
    ScriptManager scriptManager;

    @Override
    public void onEnable() {
        plugin = this;
        pluginFolder = this.getDataFolder();
        scriptsFolder = new File(pluginFolder, "scripts");
        
        try {
            pluginFolder.mkdirs();
            scriptsFolder.mkdirs();
        } catch (SecurityException e) {}

        scriptManager = new ScriptManager(plugin, scriptsFolder);

        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
            event.registrar().register(VexoraCommand.build(scriptManager), "Manage Vexora scripts"));
    }

    @Override
    public void onDisable() {
    }
}