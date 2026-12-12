package dev.automodsync.server;

import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandPermissionLevels;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;

import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class CommandAccess {
    private CommandAccess() {}

    static Predicate<CommandSourceStack> owners() {
        return Commands.hasPermission(CommandPermissionLevels.LEVEL_OWNERS);
    }

    static SuggestionProvider<CommandSourceStack> suggestions(Supplier<List<String>> values) {
        return SuggestionProviders.serverOnly((source, context, builder) -> SuggestionContext.suggest(values.get(), builder));
    }
}
