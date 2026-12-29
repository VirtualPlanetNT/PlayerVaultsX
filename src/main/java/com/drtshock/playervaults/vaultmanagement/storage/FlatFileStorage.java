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

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * The original storage: one {@code <holder>.yml} file per player, each vault under a {@code vault<N>}
 * key, stored in the {@code Vaults/} folder.
 * <p>
 * Synchronized because pending saves are retried off the main thread, and every write rewrites the whole
 * file of that player.
 */
public class FlatFileStorage implements VaultStorage {
    private static final String VAULT_KEY = "vault%d";

    private final File directory;
    private final File backupsFolder;
    private final boolean backups;
    private final Logger logger;
    private final Map<String, YamlConfiguration> cache = new ConcurrentHashMap<>();
    /** Holders whose file was left cut off by a failed write. Until one succeeds, this is the only good copy. */
    private final Map<String, YamlConfiguration> unwritten = new HashMap<>();

    public FlatFileStorage(File directory, File backupsFolder, boolean backups, Logger logger) {
        this.directory = directory;
        this.backupsFolder = backupsFolder;
        this.backups = backups;
        this.logger = logger;
        if (!directory.exists()) {
            directory.mkdirs();
        }
    }

    private File file(String holder) {
        return new File(this.directory, holder + ".yml");
    }

    /** Returns the config in memory, else loads from disk, else (createIfMissing) an empty config, else null. */
    private YamlConfiguration read(String holder, boolean createIfMissing) throws StorageException {
        YamlConfiguration known = this.unwritten.getOrDefault(holder, this.cache.get(holder));
        if (known != null) {
            return known;
        }
        File file = file(holder);
        if (file.exists()) {
            return readFile(file);
        }
        return createIfMissing ? new YamlConfiguration() : null;
    }

    /** Like {@link YamlConfiguration#loadConfiguration(File)}, which returns an empty config for a damaged file. */
    static YamlConfiguration readFile(File file) throws StorageException {
        // An interrupted write can leave zero bytes, and that is also valid YAML for "no vaults".
        File backup = new File(new File(file.getParentFile(), "backups"), file.getName());
        if (file.length() == 0 && backup.length() > 0) {
            throw new StorageException("'" + file + "' is empty but its backup is not. Restore it from '" + backup + "', or delete it if that player has no vaults");
        }
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(file);
        } catch (IOException | InvalidConfigurationException e) {
            throw new StorageException("Could not read '" + file + "'. If it is damaged, restore it from the backups folder", e);
        }
        return yaml;
    }

    /** Writes the whole file of a holder. If it fails, nothing that was stored or is in the config gets lost. */
    private void write(String holder, YamlConfiguration yaml) throws StorageException {
        File file = file(holder);
        File backup = null;
        // A cut-off file must not replace the good backup.
        if (this.backups && this.backupsFolder != null && file.exists() && !this.unwritten.containsKey(holder)) {
            backup = new File(this.backupsFolder, holder + ".yml");
            try {
                Files.createDirectories(this.backupsFolder.toPath());
                // Not Files.copy(): on Windows it also copies "read-only", and that backup could never be replaced.
                Files.write(backup.toPath(), Files.readAllBytes(file.toPath()));
            } catch (IOException e) {
                throw new StorageException("Could not back up '" + file + "', so it has not been modified", e);
            }
        }
        try {
            if (yaml.getKeys(false).isEmpty()) {
                Files.deleteIfExists(file.toPath());
            } else {
                yaml.save(file);
            }
        } catch (IOException e) {
            if (backup == null || !restore(backup, file)) {
                this.unwritten.put(holder, yaml);
            }
            throw new StorageException("Could not write '" + file + "'", e);
        }
        this.unwritten.remove(holder);
        this.cache.replace(holder, yaml);
    }

    private boolean restore(File backup, File file) {
        try {
            Files.move(backup.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            this.logger.warning("Could not put '" + backup + "' back in place: " + e);
            return false;
        }
    }

    @Override
    public synchronized String loadVault(String holder, int number) throws StorageException {
        YamlConfiguration yaml = read(holder, false);
        return yaml == null ? null : yaml.getString(String.format(VAULT_KEY, number));
    }

    @Override
    public synchronized void saveVault(String holder, int number, String data) throws StorageException {
        YamlConfiguration yaml = read(holder, true);
        yaml.set(String.format(VAULT_KEY, number), data);
        write(holder, yaml);
    }

    @Override
    public synchronized boolean exists(String holder, int number) throws StorageException {
        YamlConfiguration yaml = read(holder, false);
        return yaml != null && yaml.contains(String.format(VAULT_KEY, number));
    }

    @Override
    public synchronized Set<Integer> listVaults(String holder) throws StorageException {
        YamlConfiguration yaml = read(holder, false);
        return yaml == null ? new HashSet<>() : vaultNumbers(yaml);
    }

    static Set<Integer> vaultNumbers(YamlConfiguration yaml) {
        Set<Integer> out = new HashSet<>();
        for (String key : yaml.getKeys(false)) {
            if (key.startsWith("vault")) {
                try {
                    out.add(Integer.parseInt(key.substring(5)));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return out;
    }

    @Override
    public synchronized void deleteVault(String holder, int number) throws StorageException {
        YamlConfiguration yaml = read(holder, false);
        if (yaml == null) {
            return;
        }
        String key = String.format(VAULT_KEY, number);
        Object previous = yaml.get(key);
        yaml.set(key, null);
        try {
            write(holder, yaml);
        } catch (StorageException e) {
            yaml.set(key, previous); // still stored, so it must still be there in memory too
            throw e;
        }
    }

    @Override
    public synchronized void deleteAll(String holder) throws StorageException {
        File file = file(holder);
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException e) {
            throw new StorageException("Could not delete '" + file + "'", e);
        }
        this.unwritten.remove(holder);
        this.cache.remove(holder);
    }

    @Override
    public int purge(long maxAgeMillis) {
        File[] files = this.directory.listFiles();
        if (files == null) {
            return 0;
        }
        long now = System.currentTimeMillis();
        int removed = 0;
        for (File file : files) {
            if (file.isDirectory()) {
                continue;
            }
            if (now - file.lastModified() > maxAgeMillis) {
                this.logger.info("Deleting vault file (cleanup): " + file.getName());
                if (file.delete()) {
                    removed++;
                }
            }
        }
        return removed;
    }

    @Override
    public boolean isEmpty() {
        File[] files = this.directory.listFiles((dir, name) -> name.endsWith(".yml"));
        return files == null || files.length == 0;
    }

    @Override
    public synchronized void preload(String holder) throws StorageException {
        File file = file(holder);
        if (file.exists() && !this.unwritten.containsKey(holder)) {
            this.cache.put(holder, readFile(file));
        }
    }

    @Override
    public void unload(String holder) {
        this.cache.remove(holder);
    }

    @Override
    public synchronized Map<String, Map<Integer, String>> unwritten() {
        Map<String, Map<Integer, String>> out = new HashMap<>();
        this.unwritten.forEach((holder, yaml) -> {
            Map<Integer, String> vaults = new HashMap<>();
            for (int number : vaultNumbers(yaml)) {
                vaults.put(number, yaml.getString(String.format(VAULT_KEY, number)));
            }
            out.put(holder, vaults);
        });
        return out;
    }

    @Override
    public String name() {
        return "flatfile";
    }
}
