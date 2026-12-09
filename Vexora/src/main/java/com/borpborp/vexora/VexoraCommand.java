package com.borpborp.vexora;

import java.io.File;
import java.io.IOException;

import org.bukkit.command.CommandSender;

import com.borpborp.vexora.core.ScriptManager;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.tree.LiteralCommandNode;

import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;

import net.kyori.adventure.text.Component;

public final class VexoraCommand {
    private VexoraCommand() {}

    public static LiteralCommandNode<CommandSourceStack> build(ScriptManager manager) {
        return Commands.literal("vexora")
            .requires(source -> source.getSender().hasPermission("vexora.admin"))
            .then(Commands.literal("load")
                .then(Commands.argument("script", StringArgumentType.word())
                    .suggests(fileSuggestions(manager))
                    .executes(context -> load(context, manager, false))))
            .then(Commands.literal("reload")
                .then(Commands.argument("script", StringArgumentType.word())
                    .suggests(fileSuggestions(manager))
                    .executes(context -> load(context, manager, true))))
            .then(Commands.literal("unload")
                .then(Commands.argument("script", StringArgumentType.word())
                    .suggests(loadedSuggestions(manager))
                    .executes(context -> unload(context, manager))))
            .build();
    }

    private static String withExtension(String name) {
        return name.endsWith(".vex") ? name : name + ".vex";
    }

    private static SuggestionProvider<CommandSourceStack> fileSuggestions(ScriptManager manager) {
        return (context, builder) -> {
            File[] files = manager.getScriptsFolder().listFiles((dir, name) -> name.endsWith(".vex"));
            if (files != null) {
                for (File file : files) builder.suggest(file.getName());
            }
            return builder.buildFuture();
        };
    }

    private static SuggestionProvider<CommandSourceStack> loadedSuggestions(ScriptManager manager) {
        return (context, builder) -> {
            for (String name : manager.getLoadedScripts()) builder.suggest(name);
            return builder.buildFuture();
        };
    }

    private static int load(CommandContext<CommandSourceStack> context, ScriptManager manager, boolean reload) {
        CommandSender sender = context.getSource().getSender();
        String name = withExtension(StringArgumentType.getString(context, "script"));

        if (!new File(manager.getScriptsFolder(), name).exists()) {
            sender.sendMessage(Component.text("No script named " + name));
            return 0;
        }

        try {
            boolean ok = reload ? manager.reloadScript(name) : manager.loadScript(name);
            String message = ok
                ? (reload ? "Reloaded " : "Loaded ") + name
                : "Failed to load " + name + " (see the console)";
            sender.sendMessage(Component.text(message));
            return ok ? 1 : 0;
        } catch (IOException e) {
            sender.sendMessage(Component.text("Couldn't read " + name + ": " + e.getMessage()));
            return 0;
        }
    }

    private static int unload(CommandContext<CommandSourceStack> context, ScriptManager manager) {
        CommandSender sender = context.getSource().getSender();
        String name = withExtension(StringArgumentType.getString(context, "script"));

        boolean ok = manager.unloadScript(name);
        sender.sendMessage(Component.text(ok ? "Unloaded " + name : name + " isn't loaded"));
        return ok ? 1 : 0;
    }
}