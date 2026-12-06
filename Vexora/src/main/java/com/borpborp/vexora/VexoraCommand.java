package com.borpborp.vexora;

import java.io.File;
import java.io.IOException;

import com.borpborp.vexora.core.ScriptManager;
import com.mojang.brigadier.arguments.StringArgumentType;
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
                    .suggests((context, builder) -> {
                        File[] files = manager.getScriptsFolder().listFiles((dir, name) -> name.endsWith(".vex"));
                        if (files != null) {
                            for (File file : files) builder.suggest(file.getName());
                        }
                        return builder.buildFuture();
                    })
                    .executes(context -> {
                        String name = StringArgumentType.getString(context, "script");
                        if (!name.endsWith(".vex")) name += ".vex";

                        if (!new File(manager.getScriptsFolder(), name).exists()) {
                            context.getSource().getSender().sendMessage(Component.text("No script named " + name));
                            return 0;
                        }

                        try {
                            manager.loadScript(name);
                            context.getSource().getSender().sendMessage(Component.text("Loaded " + name + " (check the console for errors)"));
                        } catch (IOException e) {
                            context.getSource().getSender().sendMessage(Component.text("Couldn't read " + name + ": " + e.getMessage()));
                            return 0;
                        }
                        return 1;
                    })))
            .build();
    }
}