package com.rimdroid.mods;

import static org.junit.Assert.assertEquals;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** A version left out for being made for another game is not offered again, but the next one is. */
public class ModUpdatesTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void aSkippedVersionIsNotOfferedAgain() throws IOException {
        File game = tmp.getRoot(), mod = new File(game, "Mods/CE");
        mod.mkdirs();
        Files.write(new File(game, "Version.txt").toPath(), "1.6.4871 rev598".getBytes());
        ModUpdates.writeMarker(mod, "rimdroid workshop=222222 manifest=4", 0);
        assertEquals(ModUpdates.Status.UPDATE, ModUpdates.compare(mod, 5, 0));
        ModUpdates.markSkipped(mod, "rimdroid workshop=222222 manifest=5", "1.6");
        assertEquals(ModUpdates.Status.CURRENT, ModUpdates.compare(mod, 5, 0));
        assertEquals(ModUpdates.Status.UPDATE, ModUpdates.compare(mod, 6, 0));
        Files.write(new File(game, "Version.txt").toPath(), "1.7.5041 rev1065".getBytes());
        assertEquals(ModUpdates.Status.UPDATE, ModUpdates.compare(mod, 5, 0));
    }
}
