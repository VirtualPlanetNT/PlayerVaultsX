/*
 * PlayerVaultsX
 * Copyright (C) 2013 Trent Hensler
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.drtshock.playervaults.listeners;

import com.drtshock.playervaults.PlayerVaults;
import com.drtshock.playervaults.config.file.Translation;
import com.drtshock.playervaults.events.BlacklistedItemEvent;
import com.drtshock.playervaults.util.InventoryViewCompat;
import com.drtshock.playervaults.util.Permission;
import com.drtshock.playervaults.vaultmanagement.VaultHolder;
import com.drtshock.playervaults.vaultmanagement.VaultManager;
import com.drtshock.playervaults.vaultmanagement.VaultViewInfo;
import org.bukkit.Bukkit;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.WorldSaveEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

public class Listeners implements Listener {

    public final PlayerVaults plugin;
    private final VaultManager vaultManager = VaultManager.getInstance();
    // Players who have dropped something from a vault that has not been saved since
    private final Set<UUID> dropped = new HashSet<>();
    private boolean savedThisTick;

    public Listeners(PlayerVaults playerVaults) {
        this.plugin = playerVaults;
    }

    public void saveVault(Player player, Inventory inventory) {
        saveVault(player, inventory, true);
    }

    /** @param savePlayer false to save only the vault, and whoever else has it open. */
    private void saveVault(Player player, Inventory inventory, boolean savePlayer) {
        VaultViewInfo info = plugin.getInVault().remove(player.getUniqueId().toString());
        if (info == null) {
            return;
        }
        if (!(inventory.getHolder() instanceof VaultHolder)) {
            plugin.getLogger().severe("Encountered lost vault situation for player '" + player.getName() + "', instead finding a '" + inventory.getType() + "' - attempting to save the vault");
            inventory = plugin.getOpenInventories().get(info.toString());
            if (inventory == null) {
                plugin.getLogger().severe("Could not find inventory");
                return;
            }
        }

        List<Player> users = new ArrayList<>();
        for (HumanEntity viewer : inventory.getViewers()) {
            if (viewer instanceof Player other && !other.getUniqueId().equals(player.getUniqueId())) {
                users.add(other);
            }
        }
        boolean lastOne = users.isEmpty();
        Inventory contents = VaultManager.withItemsOnCursor(inventory, users);
        if (savePlayer) {
            users.add(player);
        }

        PlayerVaults.debug("Saving! " + inventory.getType() + " " + inventory.getClass().getSimpleName());
        try {
            // Even if others keep it open: this player's inventory is saved on quit, and the vault has to match it.
            if (!vaultManager.saveVault(contents, info.getVaultName(), info.getNumber(), users)) {
                plugin.getTL().vaultSaveFailed().title().send(player);
            }
        } catch (IllegalStateException e) {
            // Some item can't be serialized. The inventory stays in memory, and is what opens next time.
            plugin.getLogger().log(Level.SEVERE, "Could not save vault " + info.getNumber() + " of " + info.getVaultName() + ". It is only in memory until the server stops.", e);
            plugin.getTL().vaultSaveFailed().title().send(player);
            return;
        }
        if (lastOne) {
            plugin.getOpenInventories().remove(info.toString());
        }
    }

    /**
     * The autosave and /save-all save all the players and, in that same tick, fire this once per world. The
     * vaults that are open have to be saved then too: see {@link VaultManager#saveVault(Inventory, String, int, java.util.Collection)}.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldSave(WorldSaveEvent event) {
        if (this.savedThisTick || plugin.getInVault().isEmpty()) {
            return;
        }
        this.savedThisTick = true;
        Bukkit.getScheduler().runTask(plugin, () -> this.savedThisTick = false);
        plugin.saveOpenVaults(true);
    }

    /**
     * Whoever picks up the item can be saved with it while the vault it came from is still open. If the server
     * crashed then, the vault would come back with the item too.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        UUID player = event.getPlayer().getUniqueId();
        if (!plugin.getInVault().containsKey(player.toString()) || !this.dropped.add(player)) {
            return;
        }
        // Not now, because the item may still be on the cursor. Nobody can pick it up for 40 ticks, so waiting
        // is safe, and dropping a lot of items doesn't save the vault for each one.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            this.dropped.remove(player);
            plugin.saveOpenVault(player);
        }, 20);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (event.getCause() == PlayerTeleportEvent.TeleportCause.UNKNOWN) {
            return;
        }
        Player p = event.getPlayer();
        // The player will either quit, die, or close the inventory at some point
        if (plugin.getInVault().containsKey(p.getUniqueId().toString())) {
            return;
        }
        saveVault(p, InventoryViewCompat.getTopInventory(p.getOpenInventory()));
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onQuit(PlayerQuitEvent event) {
        saveVault(event.getPlayer(), InventoryViewCompat.getTopInventory(event.getPlayer().getOpenInventory()));
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        if (!plugin.getInVault().containsKey(player.getUniqueId().toString())) {
            return;
        }
        saveVault(player, InventoryViewCompat.getTopInventory(player.getOpenInventory()), false);
        // The inventory still has what is being dropped. Saving it now would duplicate it.
        Bukkit.getScheduler().runTask(plugin, player::saveData);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onClose(InventoryCloseEvent event) {
        saveVault((Player) event.getPlayer(), event.getInventory());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        Player player = event.getPlayer();
        EntityType type = event.getRightClicked().getType();
        if ((type == EntityType.VILLAGER || type == EntityType.MINECART) && PlayerVaults.getInstance().getInVault().containsKey(player.getUniqueId().toString())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player)) {
            return;
        }

        Player player = (Player) event.getWhoClicked();

        Inventory clickedInventory = event.getClickedInventory();
        if (clickedInventory != null) {
            VaultViewInfo info = PlayerVaults.getInstance().getInVault().get(player.getUniqueId().toString());
            if (info != null) {
                int num = info.getNumber();
                String inventoryTitle = InventoryViewCompat.getTitle(event.getView());
                String title = this.plugin.getVaultTitle(String.valueOf(num));
                if (inventoryTitle.equalsIgnoreCase(title)) {
                    ItemStack[] items = new ItemStack[2];
                    items[0] = event.getCurrentItem();
                    if (event.getHotbarButton() > -1 && event.getWhoClicked().getInventory().getItem(event.getHotbarButton()) != null) {
                        items[1] = event.getWhoClicked().getInventory().getItem(event.getHotbarButton());
                    }
                    if (event.getClick().name().equals("SWAP_OFFHAND")) {
                        items[1] = event.getWhoClicked().getInventory().getItemInOffHand();
                    }

                    if (!player.hasPermission(Permission.BYPASS_BLOCKED_ITEMS)) {
                        for (ItemStack item : items) {
                            if (item == null) {
                                continue;
                            }
                            if (this.isBlocked(player, item, info)) {
                                event.setCancelled(true);
                                return;
                            }
                        }
                    }
                }
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player)) {
            return;
        }

        Player player = (Player) event.getWhoClicked();

        Inventory clickedInventory = event.getInventory();
        if (clickedInventory != null) {
            VaultViewInfo info = PlayerVaults.getInstance().getInVault().get(player.getUniqueId().toString());
            if (info != null) {
                int num = info.getNumber();
                String inventoryTitle = InventoryViewCompat.getTitle(event.getView());
                String title = this.plugin.getVaultTitle(String.valueOf(num));
                if ((inventoryTitle != null && inventoryTitle.equalsIgnoreCase(title)) && event.getNewItems() != null) {
                    if (!player.hasPermission(Permission.BYPASS_BLOCKED_ITEMS)) {
                        for (ItemStack item : event.getNewItems().values()) {
                            if (this.isBlocked(player, item, info)) {
                                event.setCancelled(true);
                                return;
                            }
                        }
                    }
                }
            }
        }
    }

    private boolean isBlocked(Player player, ItemStack item, VaultViewInfo info) {
        List<BlacklistedItemEvent.Reason> reasons = new ArrayList<>();
        Map<BlacklistedItemEvent.Reason, Translation.TL.Builder> responses = new HashMap<>();
        if (PlayerVaults.getInstance().isBlockWithModelData() && ((item.getItemMeta() instanceof ItemMeta i) && i.hasCustomModelData())) {
            reasons.add(BlacklistedItemEvent.Reason.HAS_MODEL_DATA);
            responses.put(BlacklistedItemEvent.Reason.HAS_MODEL_DATA, this.plugin.getTL().blockedItemWithModelData().title());
        }
        if (PlayerVaults.getInstance().isBlockWithoutModelData() && !((item.getItemMeta() instanceof ItemMeta i) && i.hasCustomModelData())) {
            reasons.add(BlacklistedItemEvent.Reason.HAS_NO_MODEL_DATA);
            responses.put(BlacklistedItemEvent.Reason.HAS_NO_MODEL_DATA, this.plugin.getTL().blockedItemWithoutModelData().title());
        }
        if (PlayerVaults.getInstance().isBlockedMaterial(item.getType())) {
            reasons.add(BlacklistedItemEvent.Reason.TYPE);
            responses.put(BlacklistedItemEvent.Reason.TYPE, this.plugin.getTL().blockedItem().title().with("item", item.getType().name()));
        }
        Set<Enchantment> ench = PlayerVaults.getInstance().isEnchantmentBlocked(item);
        if (!ench.isEmpty()) {
            reasons.add(BlacklistedItemEvent.Reason.ENCHANTMENT);
            responses.put(BlacklistedItemEvent.Reason.ENCHANTMENT, this.plugin.getTL().blockedItemWithEnchantments().title());
        }
        if (!reasons.isEmpty()) {
            BlacklistedItemEvent event = new BlacklistedItemEvent(player, item, reasons, info.getVaultName(), info.getNumber());
            Bukkit.getPluginManager().callEvent(event);
            if (!event.isCancelled()) {
                responses.get(event.getReasons().getFirst()).send(player);
                return true;
            }
        }
        return false;
    }
}