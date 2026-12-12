package dev.automodsync.server;

import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;

import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class CommandAccess {
    private CommandAccess() {}

    static Predicate<CommandSourceStack> owners() {
        return Commands.hasPermission(Commands.LEVEL_OWNERS);
    }

    static SuggestionProvider<CommandSourceStack> suggestions(Supplier<List<String>> values) {
        return (context, builder) -> SharedSuggestionProvider.suggest(values.get(), builder);
    }
}
