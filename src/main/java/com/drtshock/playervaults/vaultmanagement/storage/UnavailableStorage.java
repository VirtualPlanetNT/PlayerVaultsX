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

import java.util.Set;

/**
 * Stands in for a storage that failed to start and refuses everything. Using another backend instead
 * would bring back whatever old vaults it still holds, duplicating or losing items.
 */
public class UnavailableStorage implements VaultStorage {
    private final String name;

    public UnavailableStorage(String name) {
        this.name = name;
    }

    private StorageException refuse() {
        return new StorageException("The '" + this.name + "' storage could not be started; see the error logged on startup.");
    }

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public String loadVault(String holder, int number) throws StorageException {
        throw refuse();
    }

    @Override
    public void saveVault(String holder, int number, String data) throws StorageException {
        throw refuse();
    }

    @Override
    public boolean exists(String holder, int number) throws StorageException {
        throw refuse();
    }

    @Override
    public Set<Integer> listVaults(String holder) throws StorageException {
        throw refuse();
    }

    @Override
    public void deleteVault(String holder, int number) throws StorageException {
        throw refuse();
    }

    @Override
    public void deleteAll(String holder) throws StorageException {
        throw refuse();
    }

    @Override
    public int purge(long maxAgeMillis) throws StorageException {
        throw refuse();
    }

    @Override
    public boolean isEmpty() throws StorageException {
        throw refuse();
    }

    @Override
    public String name() {
        return this.name;
    }
}
