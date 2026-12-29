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

package com.drtshock.playervaults.vaultmanagement;

import com.drtshock.playervaults.PlayerVaults;
import com.drtshock.playervaults.vaultmanagement.storage.StorageException;
import com.drtshock.playervaults.vaultmanagement.storage.VaultStorage;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * High-level vault operations. Item (de)serialization stays here via
 * {@link CardboardBoxSerialization}; the actual persistence is delegated to a {@link VaultStorage}
 * backend (flatfile / H2 / MariaDB) selected in the config.
 * <p>
 * The methods that read throw {@link StorageException} when they can't tell what is stored, which is not the
 * same as the vault being empty or not existing.
 */
public class VaultManager {

    private static VaultManager instance;
    private final PlayerVaults plugin;
    private final VaultStorage storage;
    private final PendingSaves pending;
    private boolean batch;
    private boolean skipStorage;

    public VaultManager(PlayerVaults plugin) {
        this.plugin = plugin;
        this.storage = plugin.getStorage();
        this.pending = new PendingSaves(new File(plugin.getDataFolder(), "rescue"), this.storage, plugin.getLogger());
        if (this.storage.isAvailable()) {
            this.pending.load();
        }
        instance = this;
    }

    /**
     * Get the instance of this class.
     *
     * @return - instance of this class.
     */
    public static VaultManager getInstance() {
        return instance;
    }

    /**
     * Saves the inventory to the specified player and vault number.
     *
     * @param inventory The inventory to be saved.
     * @param target The player of whose file to save to.
     * @param number The vault number.
     * @return true if it is stored. If false, the storage has not accepted it yet: the contents are kept, the
     * vault is opened from them, and they will be stored as soon as possible, even after a restart.
     * @throws IllegalStateException if the items can't be serialized. In this case nothing is kept.
     */
    public boolean saveVault(Inventory inventory, String target, int number) {
        String serialized = CardboardBoxSerialization.toStorage(inventory, target);
        if (this.pending.replace(target, number, serialized)) {
            return false;
        }
        if (!this.skipStorage) {
            try {
                this.storage.saveVault(target, number, serialized);
                PlayerVaults.debug("Saved vault for " + target);
                return true;
            } catch (StorageException e) {
                this.plugin.getLogger().log(Level.SEVERE, "Could not save vault " + number + " of " + target + ". Its contents are kept and will be saved later.", e);
                this.skipStorage = this.batch;
            }
        }
        this.pending.add(target, number, serialized);
        return false;
    }

    /**
     * Same as {@link #saveVault(Inventory, String, int)}, and then saves the players who may have moved items
     * between the vault and their inventory. If only one of the two were on disk when the server crashes, those
     * items would come back in both places, or in neither.
     *
     * @param users The players who have, or had until now, the vault open.
     */
    public boolean saveVault(Inventory inventory, String target, int number, Collection<Player> users) {
        boolean stored = saveVault(inventory, target, number);
        // In this order: the storage can take seconds to fail, and a crash then would find both as they were.
        users.forEach(Player::saveData);
        return stored;
    }

    /**
     * What a player has on the cursor is not saved with the player, and is not in the vault either. It goes to
     * the saved copy of the vault, if there is room, so that a crash doesn't lose it.
     *
     * @param users The players who keep the vault open. Whoever closes it drops the item, so it would be duplicated.
     * @return A copy of the vault, only to be saved.
     */
    public static Inventory withItemsOnCursor(Inventory vault, Collection<Player> users) {
        Inventory copy = Bukkit.createInventory(null, vault.getSize());
        copy.setContents(vault.getContents());
        for (Player player : users) {
            ItemStack held = player.getItemOnCursor();
            if (held != null && held.getType() != Material.AIR) {
                copy.addItem(held.clone());
            }
        }
        return copy;
    }

    private String read(String holder, int number) throws StorageException {
        String unsaved = this.pending.get(holder, number);
        return unsaved != null ? unsaved : this.storage.loadVault(holder, number);
    }

    /**
     * Load the player's vault and return it.
     *
     * @param player The holder of the vault.
     * @param number The vault number.
     * @throws StorageException if it can't be read. It must not be opened as an empty vault.
     */
    public Inventory loadOwnVault(Player player, int number, int size) throws StorageException {
        if (size % 9 != 0) {
            size = PlayerVaults.getInstance().getDefaultVaultSize();
        }

        PlayerVaults.debug("Loading self vault for " + player.getName() + " (" + player.getUniqueId() + ')');

        String title = PlayerVaults.getInstance().getVaultTitle(String.valueOf(number));
        VaultViewInfo info = new VaultViewInfo(player.getUniqueId().toString(), number);
        if (PlayerVaults.getInstance().getOpenInventories().containsKey(info.toString())) {
            PlayerVaults.debug("Already open");
            return PlayerVaults.getInstance().getOpenInventories().get(info.toString());
        }

        VaultHolder vaultHolder = new VaultHolder(number);
        String data = read(player.getUniqueId().toString(), number);
        if (data == null) {
            PlayerVaults.debug("No vault matching number");
            Inventory inv = Bukkit.createInventory(vaultHolder, size, title);
            vaultHolder.setInventory(inv);
            return inv;
        }
        return getInventory(vaultHolder, player.getUniqueId().toString(), data, size, number, title);
    }

    /**
     * Load the player's vault and return it.
     *
     * @param name The holder of the vault.
     * @param number The vault number.
     * @throws StorageException if it can't be read. It must not be opened as an empty vault.
     */
    public Inventory loadOtherVault(String name, int number, int size) throws StorageException {
        if (size % 9 != 0) {
            size = PlayerVaults.getInstance().getDefaultVaultSize();
        }

        PlayerVaults.debug("Loading other vault for " + name);

        String holder = name;
        try {
            UUID uuid = UUID.fromString(name);
            OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(uuid);
            holder = offlinePlayer.getUniqueId().toString();
        } catch (Exception e) {
            // Not a player
        }

        String title = PlayerVaults.getInstance().getVaultTitle(String.valueOf(number));
        VaultViewInfo info = new VaultViewInfo(name, number);
        Inventory inv;
        VaultHolder vaultHolder = new VaultHolder(number);
        if (PlayerVaults.getInstance().getOpenInventories().containsKey(info.toString())) {
            PlayerVaults.debug("Already open");
            inv = PlayerVaults.getInstance().getOpenInventories().get(info.toString());
        } else {
            String data = read(holder, number);
            inv = getInventory(vaultHolder, holder, data, size, number, title);
            PlayerVaults.getInstance().getOpenInventories().put(info.toString(), inv);
        }
        return inv;
    }

    /**
     * Build an inventory from serialized data. SHOULD ONLY BE USED INTERNALLY.
     *
     * @param data the serialized vault data, may be null.
     * @return inventory (empty if data is null/blank).
     */
    private Inventory getInventory(InventoryHolder owner, String ownerName, String data, int size, int number, String title) throws StorageException {
        Inventory inventory = Bukkit.createInventory(owner, size, title);

        ItemStack[] deserialized = CardboardBoxSerialization.fromStorage(data, ownerName);

        // Check if deserialized has more used slots than the limit here.
        // Happens on change of permission or if people used the broken version.
        // In this case, players will lose items.
        if (deserialized.length > size) {
            PlayerVaults.debug("Loaded vault for " + ownerName + " and got " + deserialized.length + " items for allowed size of " + size + ". Attempting to rescue!");
            for (ItemStack stack : deserialized) {
                if (stack != null) {
                    inventory.addItem(stack);
                }
            }
        } else {
            inventory.setContents(deserialized);
        }

        PlayerVaults.debug("Loaded vault");
        return inventory;
    }

    /**
     * Gets an inventory without storing references to it. Used for dropping a players inventories on death.
     *
     * @param holder The holder of the vault.
     * @param number The vault number.
     * @return The inventory of the specified holder and vault number. Empty if the vault does not exist.
     * @throws StorageException if it can't be read.
     */
    public Inventory getVault(String holder, int number) throws StorageException {
        String serialized = read(holder, number);
        ItemStack[] contents = CardboardBoxSerialization.fromStorage(serialized, holder);
        Inventory inventory = Bukkit.createInventory(null, contents.length, holder + " vault " + number);
        inventory.setContents(contents);
        return inventory;
    }

    /**
     * Checks if a vault exists.
     *
     * @param holder holder of the vault.
     * @param number vault number.
     * @return true if the vault exists, otherwise false.
     * @throws StorageException if it can't be known.
     */
    public boolean vaultExists(String holder, int number) throws StorageException {
        return this.pending.get(holder, number) != null || this.storage.exists(holder, number);
    }

    /**
     * Gets the numbers belonging to all of a holder's vaults.
     *
     * @param holder holder
     * @return a set of the holder's vault numbers.
     * @throws StorageException if they can't be read.
     */
    public Set<Integer> getVaultNumbers(String holder) throws StorageException {
        Set<Integer> numbers = new HashSet<>(this.storage.listVaults(holder));
        numbers.addAll(this.pending.numbers(holder));
        return numbers;
    }

    /** @throws StorageException if they could not be deleted; they are all still there. */
    public void deleteAllVaults(String holder) throws StorageException {
        this.pending.deleteAll(holder);
    }

    /**
     * Deletes a players vault.
     *
     * @param sender The sender of whom to send messages to.
     * @param holder The vault holder.
     * @param number The vault number.
     */
    public void deleteVault(CommandSender sender, final String holder, final int number) {
        new BukkitRunnable() {
            @Override
            public void run() {
                try {
                    pending.delete(holder, number);
                } catch (StorageException e) {
                    plugin.getLogger().log(Level.SEVERE, "Could not delete vault " + number + " of " + holder + ". It is still there.", e);
                    if (plugin.isEnabled()) {
                        plugin.getServer().getScheduler().runTask(plugin, () -> plugin.getTL().vaultDeleteFailed().title().send(sender));
                    }
                }
            }
        }.runTaskAsynchronously(PlayerVaults.getInstance());

        OfflinePlayer player = Bukkit.getPlayer(holder);
        if (player != null) {
            if (sender.getName().equalsIgnoreCase(player.getName())) {
                this.plugin.getTL().deleteVault().title().with("vault", String.valueOf(number)).send(sender);
            } else {
                this.plugin.getTL().deleteOtherVault().title().with("vault", String.valueOf(number)).with("player", player.getName()).send(sender);
            }
        }

        String vaultName = sender instanceof Player ? ((Player) sender).getUniqueId().toString() : holder;
        PlayerVaults.getInstance().getOpenInventories().remove(new VaultViewInfo(vaultName, number).toString());
    }

    /** Hint that a holder is about to be used (called on join). Should only be run asynchronously. */
    public void cachePlayerVaultFile(String holder) {
        try {
            this.storage.preload(holder);
        } catch (StorageException e) {
            this.plugin.getLogger().log(Level.SEVERE, "Could not read the vaults of " + holder + ". They can't be opened, and will not be modified, until this is fixed.", e);
        }
    }

    /** Hint that a holder is no longer needed (called on quit). */
    public void removeCachedPlayerVaultFile(String holder) {
        this.storage.unload(holder);
    }

    /** @return false if the storage could not be started, so vaults can't be used at all. */
    public boolean isAvailable() {
        return this.storage.isAvailable();
    }

    /** @return how many vaults are waiting for the storage to accept them. */
    public int getPendingSaves() {
        return this.pending.size();
    }

    /** Tries to store the vaults that could not be saved. Should only be run asynchronously. */
    public void retryPendingSaves() {
        this.pending.retry();
    }

    /**
     * Runs something that saves several vaults. The first failure makes the rest go straight to the rescue
     * folder: each attempt on a dead database takes seconds, and a server that doesn't respond gets killed.
     */
    public void saveInBatch(Runnable saves) {
        this.batch = true;
        try {
            saves.run();
        } finally {
            this.batch = false;
            this.skipStorage = false;
        }
    }

    /** Leaves on disk whatever the storage has not accepted. Has to be called before closing the storage. */
    public void close() {
        this.pending.close();
    }
}
