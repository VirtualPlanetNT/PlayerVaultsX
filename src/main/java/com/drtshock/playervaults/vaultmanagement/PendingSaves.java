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

import com.drtshock.playervaults.vaultmanagement.storage.StorageException;
import com.drtshock.playervaults.vaultmanagement.storage.VaultStorage;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Contents of the vaults that the storage has refused to save, until it accepts them.
 * <p>
 * While a vault is in here, this is its only up-to-date copy: it has to be read from here, and a newer save
 * has to {@link #replace} the entry instead of going to the storage. That way only {@link #retry} writes that
 * vault, and something older can never end up on top of something newer.
 * <p>
 * Each entry also has a file in the rescue folder, which is read again on the next start, so neither a
 * shutdown nor a crash loses it.
 */
final class PendingSaves {
    private static final String SUFFIX = ".vault";
    private static final long WARNING_INTERVAL = TimeUnit.MINUTES.toNanos(1);

    private record Key(String holder, int number) {
        @Override
        public String toString() {
            return "vault " + this.number + " of " + this.holder;
        }
    }

    /** Has no equals() on purpose: being the same instance means that nothing newer has been saved since. */
    private static final class Entry {
        private final String data;
        private int attempts;
        private boolean onDisk;

        private Entry(String data) {
            this.data = data;
        }
    }

    private final File folder;
    private final VaultStorage storage;
    private final Logger logger;
    /** Also the lock for changing an entry together with its file. Reads don't need it. */
    private final Map<Key, Entry> entries = new ConcurrentHashMap<>();
    /** Held while the storage is writing or deleting pending vaults. The main thread only waits for it to delete or close. */
    private final ReentrantLock writing = new ReentrantLock();
    private volatile boolean closed;
    private long lastWarning = System.nanoTime() - WARNING_INTERVAL;

    PendingSaves(File folder, VaultStorage storage, Logger logger) {
        this.folder = folder;
        this.storage = storage;
        this.logger = logger;
    }

    /** Recovers what could not be saved before the server stopped. */
    void load() {
        File[] files = this.folder.listFiles((dir, name) -> name.endsWith(SUFFIX));
        if (files == null) {
            return;
        }
        for (File file : files) {
            String name = file.getName().substring(0, file.getName().length() - SUFFIX.length());
            int separator = name.lastIndexOf('_');
            try {
                Key key = new Key(name.substring(0, separator), Integer.parseInt(name.substring(separator + 1)));
                Entry entry = new Entry(Files.readString(file.toPath()));
                entry.onDisk = true;
                this.entries.put(key, entry);
            } catch (IOException | RuntimeException e) {
                this.logger.log(Level.SEVERE, "Could not read the rescued vault '" + file + "'", e);
            }
        }
        if (!this.entries.isEmpty()) {
            this.logger.warning("Recovered " + this.entries.size() + " vault(s) that could not be saved before the last stop. They will be saved now.");
        }
    }

    /** @return the serialized contents, or null if that vault has nothing pending. */
    String get(String holder, int number) {
        Entry entry = this.entries.get(new Key(holder, number));
        return entry == null ? null : entry.data;
    }

    Set<Integer> numbers(String holder) {
        Set<Integer> out = new HashSet<>();
        for (Key key : this.entries.keySet()) {
            if (key.holder.equals(holder)) {
                out.add(key.number);
            }
        }
        return out;
    }

    int size() {
        return this.entries.size();
    }

    /** @return false, doing nothing, if that vault has nothing pending. The storage has to be used then. */
    boolean replace(String holder, int number, String data) {
        Key key = new Key(holder, number);
        synchronized (this.entries) {
            if (!this.entries.containsKey(key)) {
                return false;
            }
            put(key, data);
            return true;
        }
    }

    /** To be called when the storage has failed to save a vault. */
    void add(String holder, int number, String data) {
        synchronized (this.entries) {
            put(new Key(holder, number), data);
        }
        addUnwritten();
    }

    /** A failed write may have damaged other vaults that are stored together with the one being written. */
    private void addUnwritten() {
        this.storage.unwritten().forEach((holder, vaults) -> vaults.forEach((number, data) -> {
            Key key = new Key(holder, number);
            synchronized (this.entries) {
                if (!this.entries.containsKey(key)) {
                    put(key, data);
                }
            }
        }));
    }

    private void put(Key key, String data) {
        Entry entry = new Entry(data);
        this.entries.put(key, entry);
        try {
            writeFile(key, entry);
        } catch (IOException e) {
            this.logger.log(Level.SEVERE, "Could not write the rescue file for " + key + "; for now it is only in memory", e);
        }
    }

    private void remove(Key key, Entry entry) {
        synchronized (this.entries) {
            if (!this.entries.remove(key, entry)) {
                return; // replaced by something newer
            }
            File file = file(key);
            try {
                Files.deleteIfExists(file.toPath());
            } catch (IOException e) {
                file.deleteOnExit();
                this.logger.log(Level.SEVERE, "Could not delete '" + file + "'. Delete it before the next start, or " + key + " will go back to those old contents", e);
            }
        }
    }

    /** Tries to save everything again. Not to be run on the main thread: a dead database takes its time to fail. */
    void retry() {
        if (this.entries.isEmpty() || !this.writing.tryLock()) {
            return;
        }
        try {
            // Those that failed the least go first, and the round ends on the first failure. So a dead database
            // costs a single timeout, and a vault that is never accepted doesn't hold up the others.
            List<Map.Entry<Key, Entry>> queue = new ArrayList<>(this.entries.entrySet());
            queue.sort(Comparator.comparingInt(pending -> pending.getValue().attempts));
            for (Map.Entry<Key, Entry> pending : queue) {
                if (this.closed) {
                    return;
                }
                Key key = pending.getKey();
                Entry entry = pending.getValue();
                try {
                    this.storage.saveVault(key.holder, key.number, entry.data);
                } catch (StorageException e) {
                    entry.attempts++;
                    addUnwritten();
                    if (System.nanoTime() - this.lastWarning >= WARNING_INTERVAL) {
                        this.lastWarning = System.nanoTime();
                        this.logger.log(Level.SEVERE, this.entries.size() + " vault(s) are still waiting to be saved. Last failure, " + key + ":", e);
                    }
                    return;
                }
                remove(key, entry);
                this.logger.info("Saved " + key + ", which was pending.");
            }
        } finally {
            this.writing.unlock();
        }
    }

    /** Deletes a vault from the storage and, only if that works, whatever it had pending. */
    void delete(String holder, int number) throws StorageException {
        Key key = new Key(holder, number);
        this.writing.lock();
        try {
            Entry entry = this.entries.get(key);
            this.storage.deleteVault(holder, number);
            if (entry != null) {
                remove(key, entry);
            }
        } catch (StorageException e) {
            addUnwritten();
            throw e;
        } finally {
            this.writing.unlock();
        }
    }

    /** Like {@link #delete}, for all the vaults of a holder. */
    void deleteAll(String holder) throws StorageException {
        this.writing.lock();
        try {
            Map<Key, Entry> pending = new HashMap<>(this.entries);
            this.storage.deleteAll(holder);
            pending.forEach((key, entry) -> {
                if (key.holder.equals(holder)) {
                    remove(key, entry);
                }
            });
        } finally {
            this.writing.unlock();
        }
    }

    /** Waits for the write in progress, if any, and makes sure that what is left is on disk. */
    void close() {
        this.closed = true;
        this.writing.lock();
        try {
            synchronized (this.entries) {
                if (this.entries.isEmpty()) {
                    return;
                }
                this.entries.forEach((key, entry) -> {
                    if (entry.onDisk) {
                        return;
                    }
                    try {
                        writeFile(key, entry);
                    } catch (IOException e) {
                        this.logger.log(Level.SEVERE, "Could not write the rescue file for " + key + ". Create '" + file(key) + "' by hand with these contents:\n" + entry.data, e);
                    }
                });
                this.logger.severe(this.entries.size() + " vault(s) could not be saved. Their contents are in '" + this.folder + "' and will be saved on the next start. Do not delete that folder.");
            }
        } finally {
            this.writing.unlock();
        }
    }

    private File file(Key key) {
        return new File(this.folder, key.holder + "_" + key.number + SUFFIX);
    }

    private void writeFile(Key key, Entry entry) throws IOException {
        Files.createDirectories(this.folder.toPath());
        Path target = file(key).toPath();
        // Through another file, so that a crash halfway can't leave cut-off contents to be recovered.
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(temporary, entry.data);
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        entry.onDisk = true;
    }
}
