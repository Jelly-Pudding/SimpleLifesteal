package com.jellypudding.simpleLifesteal.utils;

import com.jellypudding.simpleLifesteal.SimpleLifesteal;
import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.ban.BanListType;
import org.bukkit.BanEntry;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;
import java.util.function.Consumer;

public final class UnbanService {

    public interface Callback {
        // uuid is null if the player could not be found by name.
        // unbanned is true only if a ban record was actually removed from the database.
        void done(@Nullable UUID uuid, boolean unbanned);
    }

    private UnbanService() {}

    // Reports the player's id on the server thread or null when nobody by that name has played here.
    // A name the server has not seen lately is asked of Mojang and that is too slow for the server thread.
    public static void resolve(SimpleLifesteal plugin, String playerName, Consumer<UUID> callback) {
        if (playerName.startsWith(".")) {
            PlayerUUIDUtil.fetchBedrockUUIDAsync(plugin, playerName, callback);
            return;
        }

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            OfflinePlayer target = Bukkit.getOfflinePlayer(playerName);
            UUID uuid = target.hasPlayedBefore() || target.isOnline() ? target.getUniqueId() : null;
            Bukkit.getScheduler().runTask(plugin, () -> callback.accept(uuid));
        });
    }

    public static void unban(SimpleLifesteal plugin, String playerName, Callback callback) {
        if (playerName.startsWith(".")) {
            PlayerUUIDUtil.fetchBedrockUUIDAsync(plugin, playerName, uuid -> {
                if (uuid == null) {
                    callback.done(null, false);
                    return;
                }
                boolean removed = plugin.getDatabaseManager().removePluginBan(uuid);
                callback.done(uuid, removed);
            });
            return;
        }

        OfflinePlayer target = Bukkit.getOfflinePlayer(playerName);
        if (!target.hasPlayedBefore() && !target.isOnline()) {
            callback.done(null, false);
            return;
        }

        boolean removed = plugin.getDatabaseManager().removePluginBan(target.getUniqueId());
        callback.done(target.getUniqueId(), removed);
    }

    // True while the ban this plugin placed still stands. A /pardon lifts the ban and leaves the database record behind.
    public static boolean isBanned(SimpleLifesteal plugin, OfflinePlayer player) {
        return plugin.getDatabaseManager().isPlayerBannedByPlugin(player.getUniqueId()) && lifestealBan(plugin, player) != null;
    }

    // False when the player holds no ban from this plugin. A ban an admin placed stays.
    public static boolean removeGameBan(SimpleLifesteal plugin, OfflinePlayer player) {
        BanEntry<PlayerProfile> entry = lifestealBan(plugin, player);
        if (entry == null) return false;
        entry.remove();
        return true;
    }

    // The profile an offline player hands out has no name in it. A ban made with that one shows a blank
    // in /banlist.
    public static PlayerProfile namedProfile(OfflinePlayer player) {
        return Bukkit.getServer().createProfile(player.getUniqueId(), player.getName());
    }

    private static BanEntry<PlayerProfile> lifestealBan(SimpleLifesteal plugin, OfflinePlayer player) {
        BanList<PlayerProfile> banList = Bukkit.getBanList(BanListType.PROFILE);
        BanEntry<PlayerProfile> entry = banList.getBanEntry(namedProfile(player));
        return entry != null && plugin.getName().equals(entry.getSource()) ? entry : null;
    }
}
