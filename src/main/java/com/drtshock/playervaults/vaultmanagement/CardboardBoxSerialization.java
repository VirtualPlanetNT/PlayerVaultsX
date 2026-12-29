package com.drtshock.playervaults.vaultmanagement;

import com.drtshock.playervaults.PlayerVaults;
import com.drtshock.playervaults.vaultmanagement.storage.StorageException;
import dev.kitteh.cardboardbox.CardboardBox;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Base64;

public class CardboardBoxSerialization {
    public static String toStorage(Inventory inventory, String target) {
        try {
            return Base64.getMimeEncoder().encodeToString(writeInventory(inventory.getContents()));
        } catch (Exception e) {
            throw PlayerVaults.getInstance().addException(new IllegalStateException("Failed to save items for " + target, e));
        }
    }

    /**
     * @throws StorageException if any of the items can't be read. There is no partial result: whatever was
     * missing from it would be lost for good as soon as the vault was saved again.
     */
    public static ItemStack[] fromStorage(String data, String target) throws StorageException {
        if (data == null || data.isEmpty()) {
            ItemStack[] i = new ItemStack[6 * 9];
            for (int x = 0; x < i.length; x++) {
                i[x] = new ItemStack(Material.AIR);
            }
            return i;
        }

        try {
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(Base64.getMimeDecoder().decode(data)));
            ItemStack[] contents = new ItemStack[readLength(input)];
            for (int i = 0; i < contents.length; i++) {
                byte[] itemBytes = new byte[readLength(input)];
                input.readFully(itemBytes);
                contents[i] = CardboardBox.deserializeItem(itemBytes);
                // An empty slot is a single byte. Anything longer was an item, even if it is now read as nothing.
                if (itemBytes.length > 1 && (contents[i] == null || contents[i].getType() == Material.AIR)) {
                    throw new IOException("The item in slot " + i + " is not known to this server");
                }
            }
            return contents;
        } catch (Exception e) {
            PlayerVaults.getInstance().addException(new IllegalStateException("Failed to load items for " + target + "\n" + data, e));
            throw new StorageException("The stored items of " + target + " can't be read", e);
        }
    }

    /** No length can be greater than what is left to read. Without this, damaged data could ask for gigabytes. */
    private static int readLength(DataInputStream input) throws IOException {
        int length = input.readInt();
        if (length < 0 || length > input.available()) {
            throw new IOException("Damaged data: invalid length " + length);
        }
        return length;
    }

    public static byte[] writeInventory(ItemStack[] contents) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(contents.length);
        for (ItemStack content : contents) {
            byte[] item = CardboardBox.serializeItem(content);
            out.writeInt(item.length);
            out.write(item);
        }
        out.close();
        return bytes.toByteArray();
    }
}
