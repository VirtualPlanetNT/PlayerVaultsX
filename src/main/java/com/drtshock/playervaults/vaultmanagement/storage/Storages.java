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

import com.drtshock.playervaults.PlayerVaults;
import com.drtshock.playervaults.config.file.Config;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.configuration.file.YamlConfiguration;
import org.h2.jdbcx.JdbcDataSource;
import org.mariadb.jdbc.MariaDbDataSource;

import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Builds the configured {@link VaultStorage} and performs the one-time flatfile → SQL import.
 */
public final class Storages {
    /** Its presence in the flatfile folder means that those vaults are old, and must not be imported again. */
    private static final String IMPORTED = "ALREADY_IMPORTED.txt";

    private Storages() {
    }

    /**
     * Never replaces a storage that fails to start with another one: that would bring back whatever old
     * vaults are left in the other one. It returns an {@link UnavailableStorage} instead.
     */
    public static VaultStorage create(PlayerVaults plugin) {
        Config.Storage cfg = plugin.getConf().getStorage();
        String type = cfg.getStorageType() == null ? "flatfile" : cfg.getStorageType().trim().toLowerCase(Locale.ROOT);
        Logger log = plugin.getLogger();
        try {
            switch (type) {
                case "h2":
                    return h2(plugin, cfg, log);
                case "mariadb":
                case "mysql":
                    return mariadb(plugin, cfg, log);
                case "flatfile":
                    return flatfile(plugin);
                default:
                    throw new StorageException("Unknown storageType '" + type + "'. Use flatfile, h2 or mariadb");
            }
        } catch (Throwable t) {
            log.log(Level.SEVERE, "The '" + type + "' storage could not be started:", t);
            log.severe("==================================================================");
            log.severe("ALL VAULTS ARE BLOCKED: the '" + type + "' storage could not be started.");
            log.severe("Nobody can open, save or delete vaults. Nothing has been lost, and no");
            log.severe("other storage is being used instead. Fix the error logged above and");
            log.severe("restart the server.");
            log.severe("==================================================================");
            return new UnavailableStorage(type);
        }
    }

    private static VaultStorage flatfile(PlayerVaults plugin) {
        // From now on these are the vaults in use, so they are what has to be imported if this changes again.
        new File(plugin.getVaultData(), IMPORTED).delete();
        boolean backups = plugin.isBackupsEnabled();
        File backupsFolder = backups ? plugin.getBackupsFolder() : null;
        return new FlatFileStorage(plugin.getVaultData(), backupsFolder, backups, plugin.getLogger());
    }

    private static VaultStorage h2(PlayerVaults plugin, Config.Storage cfg, Logger log) throws Exception {
        File dbFile = new File(plugin.getDataFolder(), cfg.getH2().getFile());
        JdbcDataSource h2 = new JdbcDataSource();
        // Canonical because on Windows the 'Vaults' folder makes H2 create 'Vaults.mv.db'. With any other
        // spelling, connections opened after that look like a different (and locked) database.
        // WRITE_DELAY=0 because by default what has been saved can take half a second to reach the disk, and
        // the vault would come back as it was before if the server crashed in the meantime.
        h2.setURL("jdbc:h2:" + dbFile.getCanonicalPath() + ";DB_CLOSE_DELAY=-1;WRITE_DELAY=0");
        h2.setUser("sa");
        h2.setPassword("");
        HikariDataSource ds = pool(h2, "PlayerVaultsX-H2", 10);
        // DB_CLOSE_DELAY=-1 keeps the database (and its file lock) open until the JVM exits, so after a
        // /reload the new plugin instance couldn't open it. Hence the explicit SHUTDOWN.
        AutoCloseable closer = () -> {
            ds.close(); // first, or the pool could replace the lost connection and open the database again
            try (Connection connection = h2.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        };
        return start(plugin, ds, closer, Dialect.H2, "vaults", "h2", log);
    }

    private static VaultStorage mariadb(PlayerVaults plugin, Config.Storage cfg, Logger log) throws Exception {
        Config.Storage.MariaDB m = cfg.getMariaDB();
        StringBuilder url = new StringBuilder("jdbc:mariadb://")
                .append(m.getHost()).append(':').append(m.getPort()).append('/').append(m.getDatabase());
        String props = m.getProperties() == null ? "" : m.getProperties().trim();
        if (!props.isEmpty()) {
            url.append('?').append(props);
        }

        // Basic (lazy) DataSource: it only connects when HikariCP asks for a connection, so HikariCP
        // fully owns pooling/validation/reconnection. Credentials are passed to the driver, never the URL.
        MariaDbDataSource mariadb = new MariaDbDataSource();
        mariadb.setUser(m.getUsername());
        mariadb.setPassword(m.getPassword());
        mariadb.setUrl(url.toString());

        HikariDataSource ds = pool(mariadb, "PlayerVaultsX-MariaDB", m.getPoolSize());
        String table = (m.getTablePrefix() == null ? "" : m.getTablePrefix()) + "vaults";
        return start(plugin, ds, ds::close, Dialect.MARIADB, table, "mariadb", log);
    }

    private static VaultStorage start(PlayerVaults plugin, DataSource ds, AutoCloseable closer, Dialect dialect, String table, String name, Logger log) throws SQLException, StorageException {
        try {
            SqlVaultStorage storage = new SqlVaultStorage(ds, closer, dialect, table, name, log);
            migrateFromFlatfile(plugin, storage, log);
            return storage;
        } catch (Throwable t) {
            // Nobody will close it later: don't leave the pool, or the H2 file lock, behind.
            try {
                closer.close();
            } catch (Exception e) {
                t.addSuppressed(e);
            }
            throw t;
        }
    }

    /** Wraps a driver's lazy {@link DataSource} in a HikariCP pool with sane production defaults. */
    private static HikariDataSource pool(DataSource backing, String poolName, int maxPoolSize) {
        HikariConfig hc = new HikariConfig();
        hc.setDataSource(backing);
        hc.setPoolName(poolName);
        hc.setMaximumPoolSize(Math.max(1, maxPoolSize));
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(TimeUnit.SECONDS.toMillis(15));
        hc.setKeepaliveTime(TimeUnit.MINUTES.toMillis(5));   // ping idle connections so they don't go stale
        hc.setMaxLifetime(TimeUnit.MINUTES.toMillis(30));    // recycle before MySQL/MariaDB wait_timeout
        return new HikariDataSource(hc);
    }

    /**
     * Non-destructive one-time import of existing flatfile ({@code Vaults/}) files into an empty SQL store.
     * If anything can't be read or stored nothing is imported and the storage doesn't start: once the table
     * has a single vault the import never runs again, so what was left out would be missing for good.
     * <p>
     * It doesn't run again if the store is emptied later either, or everyone would get their old vaults back.
     * That is recorded next to the files, because whatever is in the database goes away with it.
     */
    private static void migrateFromFlatfile(PlayerVaults plugin, SqlVaultStorage sql, Logger log) throws StorageException {
        File dir = plugin.getVaultData();
        File[] files = dir == null ? null : dir.listFiles((d, n) -> n.endsWith(".yml"));
        if (files == null || files.length == 0) {
            return;
        }
        File marker = new File(dir, IMPORTED);
        if (!sql.isEmpty()) {
            if (!marker.exists()) {
                markImported(marker, log);
            }
            return;
        }
        if (marker.exists()) {
            log.warning("There are no vaults in the " + sql.name() + " storage. The old ones in '" + dir + "' have not been imported again. "
                    + "If you do want them back, delete '" + IMPORTED + "' from that folder and restart the server.");
            return;
        }
        log.info("Importing existing flatfile vaults into " + sql.name() + " storage (one-time)...");
        int[] imported = new int[2]; // vaults, players
        sql.importAll(out -> {
            List<String> unreadable = new ArrayList<>();
            for (File file : files) {
                String fileName = file.getName();
                String holder = fileName.substring(0, fileName.length() - ".yml".length());
                YamlConfiguration yaml;
                try {
                    yaml = FlatFileStorage.readFile(file);
                } catch (StorageException e) {
                    log.log(Level.SEVERE, "Can't import " + fileName, e);
                    unreadable.add(fileName);
                    continue;
                }
                int before = imported[0];
                for (int number : FlatFileStorage.vaultNumbers(yaml)) {
                    String data = yaml.getString("vault" + number);
                    if (data != null && !data.isEmpty()) {
                        out.write(holder, number, data);
                        imported[0]++;
                    }
                }
                if (imported[0] > before) {
                    imported[1]++;
                }
            }
            if (!unreadable.isEmpty()) {
                throw new StorageException("Nothing has been imported because these files can't be read: " + String.join(", ", unreadable)
                        + ". Repair them, or move them out of '" + dir + "' to import the rest without them");
            }
        });
        log.info("Imported " + imported[0] + " vaults for " + imported[1] + " players into " + sql.name() + ". Flatfile data kept as backup.");
        if (imported[0] > 0) {
            markImported(marker, log);
        }
    }

    private static void markImported(File marker, Logger log) {
        try {
            Files.writeString(marker.toPath(), """
                    The vaults in this folder are only an old copy. The ones in use are in the database (h2 or mariadb).

                    While this file is here they will not be imported again, even if the database is emptied.
                    To import them again: empty the database, delete this file and restart the server.
                    """);
        } catch (IOException e) {
            log.log(Level.WARNING, "Could not create '" + marker + "'. Before emptying the database, take the files out of that folder, or its old vaults will be imported again.", e);
        }
    }
}
