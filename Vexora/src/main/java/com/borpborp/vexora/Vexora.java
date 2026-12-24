package com.borpborp.vexora;

import java.io.File;
import java.sql.SQLException;

import org.bukkit.plugin.java.JavaPlugin;

import com.borpborp.vexora.core.ScriptManager;
import com.borpborp.vexora.storage.Storage;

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

        try {
            Storage.init(getDataFolder(), getLogger());
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void onDisable() {
        Storage.shutdown();
    }
}