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

package com.drtshock.playervaults.vaultmanagement.storage;

import java.util.Map;
import java.util.Set;

/**
 * Abstraction over where vault data lives. The stored value is the opaque, version-independent
 * serialized string produced by {@code CardboardBoxSerialization} — backends never interpret it,
 * so swapping flatfile/H2/MariaDB never affects item compatibility across MC versions.
 * <p>
 * Keys are {@code (holder, number)} where holder is usually a player UUID string.
 * <p>
 * Every operation either does its job or throws {@link StorageException}; a failure is never reported as
 * an empty result.
 */
public interface VaultStorage {

    /** @return the serialized vault data, or {@code null} if that vault does not exist. */
    String loadVault(String holder, int number) throws StorageException;

    /** Create or overwrite a vault's serialized data. Returning normally means that it is stored. */
    void saveVault(String holder, int number, String data) throws StorageException;

    boolean exists(String holder, int number) throws StorageException;

    /** @return the set of vault numbers a holder owns (may be empty). */
    Set<Integer> listVaults(String holder) throws StorageException;

    void deleteVault(String holder, int number) throws StorageException;

    void deleteAll(String holder) throws StorageException;

    /**
     * Delete vaults whose last modification is older than {@code maxAgeMillis} ago.
     *
     * @return the number of vaults/files removed.
     */
    int purge(long maxAgeMillis) throws StorageException;

    /** @return true if this store holds no vaults at all (used to drive one-time migration). */
    boolean isEmpty() throws StorageException;

    /** Optional hint that a holder is about to be used (e.g. on join). */
    default void preload(String holder) throws StorageException {
    }

    /** Optional hint that a holder is no longer needed (e.g. on quit). */
    default void unload(String holder) {
    }

    /** @return false if the storage never started, in which case every operation throws. */
    default boolean isAvailable() {
        return true;
    }

    /**
     * Vaults that right now exist only in memory because a failed write damaged what was stored,
     * by holder and number. Not just the vault being written: a backend may keep several together.
     */
    default Map<String, Map<Integer, String>> unwritten() {
        return Map.of();
    }

    /** Release any resources (connection pools, etc.). */
    default void close() {
    }

    /** Short identifier for logging, e.g. "flatfile", "h2", "mariadb". */
    String name();
}
