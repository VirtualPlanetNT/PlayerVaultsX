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

package com.drtshock.playervaults.commands;

import com.drtshock.playervaults.PlayerVaults;
import com.drtshock.playervaults.util.Permission;
import com.drtshock.playervaults.vaultmanagement.VaultManager;
import com.drtshock.playervaults.vaultmanagement.VaultOperations;
import com.drtshock.playervaults.vaultmanagement.VaultViewInfo;
import com.drtshock.playervaults.vaultmanagement.storage.StorageException;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Set;
import java.util.TreeSet;

public class VaultCommand implements CommandExecutor {
    private final PlayerVaults plugin;

    public VaultCommand(PlayerVaults plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (VaultOperations.isLocked()) {
            this.plugin.getTL().locked().title().send(sender);
            return true;
        }

        if (VaultOperations.denyIfUnavailable(sender)) {
            return true;
        }

        if (sender instanceof Player player) {
            if (PlayerVaults.getInstance().getInVault().containsKey(player.getUniqueId().toString())) {
                // don't let them open another vault.
                return true;
            }

            switch (args.length) {
                case 1:
                    if (VaultOperations.openOwnVault(player, args[0], true)) {
                        PlayerVaults.getInstance().getInVault().put(player.getUniqueId().toString(), new VaultViewInfo(player.getUniqueId().toString(), Integer.parseInt(args[0])));
                    }
                    break;
                case 2:
                    if (!player.hasPermission(Permission.ADMIN)) {
                        this.plugin.getTL().noPerms().title().send(sender);
                        break;
                    }

                    if ("list".equals(args[1])) {
                        String target = getTarget(args[0]);
                        Set<Integer> numbers;
                        try {
                            numbers = new TreeSet<>(VaultManager.getInstance().getVaultNumbers(target));
                        } catch (StorageException e) {
                            VaultOperations.reportUnreadable(sender, "the vaults of " + args[0], e);
                            break;
                        }
                        if (numbers.isEmpty()) {
                            this.plugin.getTL().vaultDoesNotExist().title().send(sender);
                        } else {
                            StringBuilder sb = new StringBuilder();
                            for (int n : numbers) {
                                sb.append(n).append(' ');
                            }

                            this.plugin.getTL().existingVaults().title().with("player", args[0]).with("vault", sb.toString().trim()).send(sender);
                        }
                        break;
                    }

                    int number;
                    try {
                        number = Integer.parseInt(args[1]);
                    } catch (NumberFormatException e) {
                        this.plugin.getTL().mustBeNumber().title().send(sender);
                        return true;
                    }

                    String target = getTarget(args[0]);

                    try {
                        if (VaultOperations.tryOpenOtherVault(player, target, args[1], true)) {
                            PlayerVaults.getInstance().getInVault().put(player.getUniqueId().toString(), new VaultViewInfo(target, number));
                        } else {
                            this.plugin.getTL().noOwnerFound().title().with("player", args[0]).send(sender);
                        }
                    } catch (StorageException e) {
                        VaultOperations.reportUnreadable(sender, "vault " + number + " of " + args[0], e);
                    }
                    break;
                default:
                    // Never advertise more vaults than the configured ceiling (matters for ops, who
                    // hold every playervaults.amount.* permission up to maxVaultAmountPermTest).
                    int maxVaults = Math.min(VaultOperations.countVaults(player), this.plugin.getMaxVaultAmountPermTest());
                    if (maxVaults <= 0) {
                        this.plugin.getTL().noVaultsAvailable().title().send(sender);
                    } else {
                        this.plugin.getTL().help().title().with("max", String.valueOf(maxVaults)).send(sender);
                    }
            }
        } else {
            this.plugin.getTL().playerOnly().title().send(sender);
        }

        return true;
    }

    private String getTarget(String name) {
        String target = name;
        OfflinePlayer searchPlayer = Bukkit.getPlayerExact(name);
        if (searchPlayer == null) {
            searchPlayer = Bukkit.getOfflinePlayer(name);
        }
        if (searchPlayer != null) {
            target = searchPlayer.getUniqueId().toString();
        }
        return target;
    }
}
