package com.jellypudding.simpleLifesteal.listeners;

import com.jellypudding.simpleLifesteal.SimpleLifesteal;
import com.jellypudding.simpleLifesteal.managers.PlayerDataManager;
import com.jellypudding.simpleLifesteal.utils.HeartItemUtil;
import com.jellypudding.simpleLifesteal.utils.PlayerNameUtil;
import com.jellypudding.simpleLifesteal.utils.UnbanService;
import io.papermc.paper.ban.BanListType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

import java.awt.Color;
import java.util.Date;
import java.util.HashMap;
import java.util.UUID;
import java.util.logging.Level;

public class PlayerListener implements Listener {

    private final SimpleLifesteal plugin;
    private final PlayerDataManager playerDataManager;
    private final HeartItemUtil heartItemUtil;
    private final NamespacedKey battleLockKey;

    public PlayerListener(SimpleLifesteal plugin) {
        this.plugin = plugin;
        this.playerDataManager = plugin.getPlayerDataManager();
        this.heartItemUtil = plugin.getHeartItemUtil();
        this.battleLockKey = new NamespacedKey("battlelock", "combat_log_player_id");
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID playerUuid = player.getUniqueId();

        // A player who can join is not banned. A /pardon leaves the record behind.
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> plugin.getDatabaseManager().removePluginBan(playerUuid));

        if (plugin.getGracePeriodManager() != null && plugin.getGracePeriodManager().handlePlayerJoin(player)) {
            return;
        }

        playerDataManager.loadPlayerData(player, loadedHearts -> {
            if (!player.isOnline()) return;
            if (loadedHearts <= 0) {
                int startingHearts = plugin.getStartingHearts();
                plugin.getLogger().info(player.getName() + " joined with 0 hearts. Resetting to " + startingHearts + ".");
                playerDataManager.setPlayerHearts(playerUuid, startingHearts);
                player.sendMessage(Component.text("Your hearts have been reset!", NamedTextColor.GOLD));
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID playerUuid = event.getPlayer().getUniqueId();

        if (plugin.getGracePeriodManager() != null && plugin.getGracePeriodManager().handlePlayerQuit(playerUuid)) {
            return;
        }

        playerDataManager.savePlayerData(playerUuid, true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        Player killer = victim.getKiller();
        boolean killed = killer != null && !killer.equals(victim);

        if (plugin.isPlayerInGracePeriod(victim.getUniqueId())) {
            victim.sendMessage(Component.text("Grace period protected you from losing a heart!", NamedTextColor.GREEN));
            if (killed) {
                killer.sendMessage(noHeartStolen(victim.displayName()));
            }
            return;
        }

        int currentHearts = playerDataManager.getPlayerHearts(victim.getUniqueId());
        int newHearts = Math.max(0, currentHearts - 1);
        playerDataManager.removeHearts(victim.getUniqueId(), 1);

        if (newHearts > 0) {
            victim.sendMessage(Component.text("You lost a heart! You now have " + newHearts + (newHearts == 1 ? " heart." : " hearts."), NamedTextColor.RED));
        } else {
            victim.sendMessage(Component.text("You lost your final heart!", NamedTextColor.RED));
            banPlayer(victim);
        }

        if (killed) {
            giveStolenHeart(killer, Component.text("You stole a heart, but your hearts are full!", NamedTextColor.GREEN),
                    Component.text("You stole a heart!", NamedTextColor.GREEN));
        }
    }

    // BattleLock takes its NPC out of the world on the blow that would kill it. No death follows.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onNpcDamageByPlayer(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Villager npc) || event.getFinalDamage() < npc.getHealth()) {
            return;
        }

        // Also the player behind an arrow or a crystal or lit TNT.
        Player killer = event.getDamageSource().getCausingEntity() instanceof Player player ? player : null;
        settleCombatLog(npc, killer, false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onNpcDeath(EntityDeathEvent event) {
        if (event.getEntity() instanceof Villager npc) {
            settleCombatLog(npc, null, true);
        }
    }

    // A combat logger pays a heart when their NPC goes. A player who killed it takes that heart.
    private void settleCombatLog(Villager npc, Player killer, boolean environmental) {
        if (!npc.getPersistentDataContainer().has(battleLockKey, PersistentDataType.STRING)) {
            return;
        }

        String playerUuidString = npc.getPersistentDataContainer().get(battleLockKey, PersistentDataType.STRING);
        String event = environmental ? "death" : "damage";
        try {
            UUID combatLoggerUuid = UUID.fromString(playerUuidString);
            OfflinePlayer combatLogger = Bukkit.getOfflinePlayer(combatLoggerUuid);
            String loggerName = combatLogger.getName() != null ? combatLogger.getName() : combatLoggerUuid.toString();

            int loggerHearts = playerDataManager.getPlayerHearts(combatLoggerUuid);

            boolean loggerInGracePeriod = plugin.getGracePeriodManager() != null &&
                plugin.getGracePeriodManager().checkGracePeriodEligibility(combatLoggerUuid);

            if (loggerInGracePeriod) {
                plugin.getLogger().info("Combat logger " + loggerName + " is in grace period. No heart lost"
                        + (environmental ? " from environmental NPC death." : "."));
            } else if (loggerHearts <= 0) {
                // Should never happen.
                plugin.getLogger().warning("Combat logger " + loggerName + " already had 0 or fewer hearts (" + loggerHearts + "). No action taken.");
                return;
            } else {
                playerDataManager.removeHearts(combatLoggerUuid, 1);

                if (environmental) {
                    plugin.getLogger().info("Combat logger " + loggerName + " lost a heart due to environmental NPC death. Hearts: " + loggerHearts + " -> " + (loggerHearts - 1));
                }
                if (loggerHearts == 1) {
                    plugin.getLogger().info("Combat logger " + loggerName + " reached 0 hearts"
                            + (environmental ? " from environmental death" : "") + ". Banning...");
                    banOfflinePlayer(combatLogger, npc.getLocation());
                }
            }

            if (killer == null) {
                return;
            }
            if (killer.getUniqueId().equals(combatLoggerUuid)) {
                plugin.getLogger().warning("Killer was the same as the combat logger. No heart added.");
                return;
            }

            Component loggerDisplayName = PlayerNameUtil.getFormattedPlayerName(plugin.getChromaTagAPI(), combatLoggerUuid, loggerName);
            if (loggerInGracePeriod) {
                killer.sendMessage(noHeartStolen(loggerDisplayName));
                return;
            }

            Component kill = Component.text("You killed ", NamedTextColor.GREEN)
                    .append(loggerDisplayName)
                    .append(Component.text("'s combat logged NPC", NamedTextColor.GREEN));
            giveStolenHeart(killer, kill.append(Component.text(", but your hearts are full!", NamedTextColor.GREEN)),
                    kill.append(Component.text(" and stole a heart!", NamedTextColor.GREEN)));

        } catch (IllegalArgumentException e) {
            plugin.getLogger().log(Level.SEVERE, "Error parsing BattleLock NPC UUID from " + event + " event: " + playerUuidString, e);
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "An unexpected error occurred processing BattleLock NPC death from " + event + " event: " + playerUuidString, e);
        }
    }

    private static Component noHeartStolen(Component victimName) {
        return victimName.append(Component.text(" is in their grace period. No heart stolen.", NamedTextColor.GRAY));
    }

    // Each line opens with what the killer did. A killer with full hearts gets the heart as an item.
    private void giveStolenHeart(Player killer, Component full, Component gained) {
        UUID killerUuid = killer.getUniqueId();

        if (plugin.isPlayerInGracePeriod(killerUuid)) {
            killer.sendMessage(Component.text("You are in your grace period. No heart gained.", NamedTextColor.GRAY));
        } else if (playerDataManager.getPlayerHearts(killerUuid) >= plugin.getPlayerMaxHearts(killerUuid)) {
            boolean dropped = giveOrDropHeartItem(killer);
            killer.sendMessage(full.append(Component.text(" A heart item was "
                    + (dropped ? "dropped at your feet" : "added to your inventory") + ".", NamedTextColor.GREEN)));
        } else {
            playerDataManager.addHearts(killerUuid, 1);
            int killerNewHearts = playerDataManager.getPlayerHearts(killerUuid);
            killer.sendMessage(gained.append(Component.text(" You now have ", NamedTextColor.GREEN))
                    .append(Component.text(killerNewHearts, NamedTextColor.RED))
                    .append(Component.text((killerNewHearts == 1 ? " heart." : " hearts."), NamedTextColor.GREEN)));
        }
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onHeartConsume(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        Action action = event.getAction();

        // Allow right-click in air or on blocks
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }

        // A right click on a block that can be used does not consume the heart.
        if (action == Action.RIGHT_CLICK_BLOCK) {
            Block clickedBlock = event.getClickedBlock();
            if (clickedBlock != null && hasBlockInteraction(clickedBlock.getType())) {
                return;
            }
        }

        ItemStack item = event.getItem();
        if (item == null || item.getItemMeta() == null) {
            return;
        }

        if (heartItemUtil.isHeartItem(item)) {
            // Cancel the event to prevent normal item interaction
            event.setCancelled(true);

            // Check if player is in grace period
            if (plugin.isPlayerInGracePeriod(player.getUniqueId())) {
                player.sendMessage(Component.text("You cannot consume hearts during your grace period.", NamedTextColor.RED));
                return;
            }

            // Check if player is already at max hearts
            int currentHearts = playerDataManager.getPlayerHearts(player.getUniqueId());
            int maxHearts = plugin.getPlayerMaxHearts(player.getUniqueId());
            
            if (currentHearts >= maxHearts) {
                player.sendMessage(Component.text("You are already at maximum hearts (", NamedTextColor.RED)
                        .append(Component.text(maxHearts, NamedTextColor.YELLOW))
                        .append(Component.text(")", NamedTextColor.RED)));
                return;
            }

            // Consume the item
            if (item.getAmount() > 1) {
                item.setAmount(item.getAmount() - 1);
            } else {
                if (event.getHand() == EquipmentSlot.HAND) {
                    player.getInventory().setItemInMainHand(null);
                } else {
                    player.getInventory().setItemInOffHand(null);
                }
            }

            // Add heart to player
            playerDataManager.addHearts(player.getUniqueId(), 1);
            int newHeartCount = playerDataManager.getPlayerHearts(player.getUniqueId());

            player.sendMessage(Component.text("You consumed a heart. You now have ", NamedTextColor.GREEN)
                    .append(Component.text(newHeartCount, NamedTextColor.RED))
                    .append(Component.text(" heart" + (newHeartCount == 1 ? "" : "s") + ".", NamedTextColor.GREEN)));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onHeartItemConsume(PlayerItemConsumeEvent event) {
        ItemStack item = event.getItem();
        if (item == null || item.getItemMeta() == null) {
            return;
        }

        // Prevent normal consumption of heart apples - they should only be consumed via right-click.
        if (heartItemUtil.isHeartItem(item)) {
            event.setCancelled(true);
        }
    }

    private boolean hasBlockInteraction(Material material) {
        return switch (material) {
            // Storage blocks
            case CHEST, TRAPPED_CHEST, ENDER_CHEST, BARREL,
                 SHULKER_BOX, WHITE_SHULKER_BOX, ORANGE_SHULKER_BOX, MAGENTA_SHULKER_BOX, LIGHT_BLUE_SHULKER_BOX, YELLOW_SHULKER_BOX, LIME_SHULKER_BOX, PINK_SHULKER_BOX, GRAY_SHULKER_BOX, LIGHT_GRAY_SHULKER_BOX, CYAN_SHULKER_BOX, PURPLE_SHULKER_BOX, BLUE_SHULKER_BOX, BROWN_SHULKER_BOX, GREEN_SHULKER_BOX, RED_SHULKER_BOX, BLACK_SHULKER_BOX,

            // Copper chests
                 COPPER_CHEST, EXPOSED_COPPER_CHEST, WEATHERED_COPPER_CHEST, OXIDIZED_COPPER_CHEST,
                 WAXED_COPPER_CHEST, WAXED_EXPOSED_COPPER_CHEST, WAXED_WEATHERED_COPPER_CHEST, WAXED_OXIDIZED_COPPER_CHEST,

            // Utility/crafting blocks
                 CRAFTING_TABLE, ENCHANTING_TABLE, ANVIL, CHIPPED_ANVIL, DAMAGED_ANVIL,
                 FURNACE, BLAST_FURNACE, SMOKER, BREWING_STAND,
                 GRINDSTONE, LOOM, STONECUTTER, CARTOGRAPHY_TABLE, FLETCHING_TABLE, SMITHING_TABLE,
                 CRAFTER, CHISELED_BOOKSHELF, LECTERN, COMPOSTER,
                 DISPENSER, DROPPER, HOPPER,
                 JUKEBOX, NOTE_BLOCK, DECORATED_POT,
                 BEEHIVE, BEE_NEST, CAMPFIRE, SOUL_CAMPFIRE, BELL,
                 RESPAWN_ANCHOR, LODESTONE,

            // Doors
                 ACACIA_DOOR, BIRCH_DOOR, DARK_OAK_DOOR, JUNGLE_DOOR, OAK_DOOR, SPRUCE_DOOR, MANGROVE_DOOR, CHERRY_DOOR, BAMBOO_DOOR, PALE_OAK_DOOR, CRIMSON_DOOR, WARPED_DOOR, IRON_DOOR,
                 COPPER_DOOR, EXPOSED_COPPER_DOOR, WEATHERED_COPPER_DOOR, OXIDIZED_COPPER_DOOR,
                 WAXED_COPPER_DOOR, WAXED_EXPOSED_COPPER_DOOR, WAXED_WEATHERED_COPPER_DOOR, WAXED_OXIDIZED_COPPER_DOOR,

            // Trapdoors
                 ACACIA_TRAPDOOR, BIRCH_TRAPDOOR, DARK_OAK_TRAPDOOR, JUNGLE_TRAPDOOR, OAK_TRAPDOOR, SPRUCE_TRAPDOOR, MANGROVE_TRAPDOOR, CHERRY_TRAPDOOR, BAMBOO_TRAPDOOR, PALE_OAK_TRAPDOOR, CRIMSON_TRAPDOOR, WARPED_TRAPDOOR, IRON_TRAPDOOR,
                 COPPER_TRAPDOOR, EXPOSED_COPPER_TRAPDOOR, WEATHERED_COPPER_TRAPDOOR, OXIDIZED_COPPER_TRAPDOOR,
                 WAXED_COPPER_TRAPDOOR, WAXED_EXPOSED_COPPER_TRAPDOOR, WAXED_WEATHERED_COPPER_TRAPDOOR, WAXED_OXIDIZED_COPPER_TRAPDOOR,

            // Buttons
                 LEVER, ACACIA_BUTTON, BIRCH_BUTTON, DARK_OAK_BUTTON, JUNGLE_BUTTON, OAK_BUTTON, SPRUCE_BUTTON, MANGROVE_BUTTON, CHERRY_BUTTON, BAMBOO_BUTTON, PALE_OAK_BUTTON, CRIMSON_BUTTON, WARPED_BUTTON, STONE_BUTTON, POLISHED_BLACKSTONE_BUTTON,

            // Fence gates
                 ACACIA_FENCE_GATE, BIRCH_FENCE_GATE, DARK_OAK_FENCE_GATE, JUNGLE_FENCE_GATE, OAK_FENCE_GATE, SPRUCE_FENCE_GATE, MANGROVE_FENCE_GATE, CHERRY_FENCE_GATE, BAMBOO_FENCE_GATE, PALE_OAK_FENCE_GATE, CRIMSON_FENCE_GATE, WARPED_FENCE_GATE -> true;
            default -> false;
        };
    }

    private boolean giveOrDropHeartItem(Player player) {
        ItemStack heartItem = heartItemUtil.createHeartItem(1);
        HashMap<Integer, ItemStack> leftover = player.getInventory().addItem(heartItem);
        if (!leftover.isEmpty()) {
            player.getWorld().dropItemNaturally(player.getLocation(), leftover.values().iterator().next());
            return true;
        }
        return false;
    }

    private void banPlayer(Player player) {
        String playerName = player.getName();
        UUID playerUUID = player.getUniqueId();
        String finalBanMessage = banMessage();
        String banSource = plugin.getName();

        Location playerLocation = player.getLocation();
        player.getWorld().strikeLightningEffect(playerLocation);

        Bukkit.getScheduler().runTask(plugin, () -> {
            player.ban(finalBanMessage, (Date) null, banSource, true);
            plugin.getDatabaseManager().addPluginBan(playerUUID, finalBanMessage);
            plugin.getLogger().info("Banned player " + playerName + " (" + playerUUID + ") for running out of hearts.");

            announceBan(player.displayName(), playerName, "ran out of hearts and was banned!");
        });
    }

    private void banOfflinePlayer(OfflinePlayer player, Location lightningLocation) {
        UUID playerUUID = player.getUniqueId();
        String playerName = player.getName() != null ? player.getName() : playerUUID.toString();
        String finalBanMessage = banMessage();
        String banSource = plugin.getName();

        if (lightningLocation != null) {
            lightningLocation.getWorld().strikeLightningEffect(lightningLocation);
        }

        Bukkit.getScheduler().runTask(plugin, () -> {
            Bukkit.getBanList(BanListType.PROFILE).addBan(UnbanService.namedProfile(player), finalBanMessage, (Date) null, banSource);
            plugin.getDatabaseManager().addPluginBan(playerUUID, finalBanMessage);
            plugin.getLogger().info("Banned offline player " + playerName + " (" + playerUUID + ") for running out of hearts.");

            announceBan(PlayerNameUtil.getFormattedPlayerName(plugin.getChromaTagAPI(), playerUUID, playerName), playerName,
                    "ran out of hearts and was banned (whilst offline)!");
        });
    }

    private String banMessage() {
        Component message = LegacyComponentSerializer.legacyAmpersand().deserialize(plugin.getBanMessage());
        return LegacyComponentSerializer.legacySection().serialize(message);
    }

    private void announceBan(Component displayName, String playerName, String event) {
        int banCount = plugin.getDatabaseManager().getTotalHeartBans();
        Bukkit.broadcast(displayName
                .append(Component.text(" " + event + " ", NamedTextColor.GRAY))
                .append(Component.text("(", NamedTextColor.DARK_GRAY))
                .append(Component.text("Total bans: ", NamedTextColor.GRAY))
                .append(Component.text(banCount, NamedTextColor.RED, TextDecoration.BOLD))
                .append(Component.text(")", NamedTextColor.DARK_GRAY)));

        if (plugin.isDiscordRelayAPIReady()) {
            com.jellypudding.discordRelay.DiscordRelayAPI.sendFormattedMessage(
                "Lifesteal Ban",
                playerName + " " + event + " (Total bans: " + banCount + ")",
                Color.RED
            );
        }
    }
}
