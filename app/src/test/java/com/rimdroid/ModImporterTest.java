package com.rimdroid;

import static org.junit.Assert.*;

import com.rimdroid.mods.ModUpdates;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** An update goes into the mod's own folder, and the old copy goes only once the new one is whole. */
public class ModImporterTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private File mods;

    @Before public void setUp() { mods = new File(tmp.getRoot(), "game/Mods"); assertTrue(mods.mkdirs()); }

    private static String about(String id) { return "<ModMetaData><packageId>" + id + "</packageId></ModMetaData>"; }

    private void write(File f, String text) throws IOException {
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private void installed(String folder, String packageId, String workshopId) throws IOException {
        File d = new File(mods, folder);
        write(new File(d, "About/About.xml"), about(packageId));
        if (workshopId != null) write(new File(d, "About/PublishedFileId.txt"), workshopId);
        write(new File(d, "old.txt"), "old");
    }

    /** names and texts in turn; {@code comment} may be null. */
    private File zip(String comment, String... entries) throws IOException {
        File f = tmp.newFile();
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(f))) {
            if (comment != null) z.setComment(comment);
            for (int i = 0; i < entries.length; i += 2) {
                z.putNextEntry(new ZipEntry(entries[i]));
                z.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return f;
    }

    private String[] folders() { String[] n = mods.list(); Arrays.sort(n); return n; }

    private void noLeftovers() { assertArrayEquals(new String[] { "Mods" }, mods.getParentFile().list()); }

    @Test public void updateReplacesTheModInItsOwnFolder() throws IOException {
        installed("Harmony", "Brrainz.Harmony", null);
        File z = zip("rimdroid workshop=2009463077 manifest=5", "About/About.xml", about("brrainz.harmony"), "new.txt", "new");
        assertTrue(ModImporter.importZip(z, mods, "Harmony_2009463077").ok());
        assertArrayEquals(new String[] { "Harmony" }, folders());
        assertTrue(new File(mods, "Harmony/new.txt").isFile());
        assertFalse(new File(mods, "Harmony/old.txt").exists());
        assertEquals(2009463077L, ModUpdates.workshopId(new File(mods, "Harmony")));
        noLeftovers();
    }

    @Test public void earlierDoubleCopiesOfTheSameItemBecomeOne() throws IOException {
        installed("Harmony", "brrainz.harmony", "2009463077");
        installed("Harmony_2009463077", "brrainz.harmony", null);
        File z = zip("rimdroid workshop=2009463077 manifest=5", "About/About.xml", about("brrainz.harmony"));
        assertTrue(ModImporter.importZip(z, mods, "Harmony_2009463077").ok());
        assertArrayEquals(new String[] { "Harmony_2009463077" }, folders());
    }

    @Test public void anotherWorkshopItemWithTheSamePackageIdIsKept() throws IOException {
        installed("Fork", "a.b", "111111");
        File z = zip("rimdroid workshop=222222 manifest=5", "About/About.xml", about("a.b"));
        assertTrue(ModImporter.importZip(z, mods, "Original_222222").ok());
        assertArrayEquals(new String[] { "Fork", "Original_222222" }, folders());
        assertTrue(new File(mods, "Fork/old.txt").isFile());
    }

    @Test public void twoCopiesInOneZipDoNotReplaceEachOther() throws IOException {
        File z = zip(null, "ModA/About/About.xml", about("a.b"), "ModB/About/About.xml", about("a.b"));
        assertTrue(ModImporter.importZip(z, mods, "pack").ok());
        assertArrayEquals(new String[] { "ModA", "ModB" }, folders());
    }

    @Test public void aDamagedZipLeavesTheOldModAlone() throws IOException {
        installed("Mod", "a.b", null);
        char[] big = new char[200000];
        for (int i = 0; i < big.length; i++) big[i] = (char) ('a' + (i * 31 + i / 7) % 26);
        File z = zip(null, "Mod/About/About.xml", about("a.b"), "Mod/big.txt", new String(big));
        try (RandomAccessFile r = new RandomAccessFile(z, "rw")) { r.seek(z.length() / 2); r.write(new byte[400]); }
        assertFalse(ModImporter.importZip(z, mods, "Mod").ok());
        assertTrue(new File(mods, "Mod/old.txt").isFile());
        noLeftovers();
    }

    @Test public void anArchiveOfUnknownVersionIsAsOldAsItsFile() throws IOException {
        File z = zip(null, "Mod/About/About.xml", about("a.b"));
        assertTrue(ModImporter.importZip(z, mods, "Mod", 1_700_000_000_000L).ok());
        assertEquals("1700000000000", marker("Mod").getProperty("installed"));
        File tagged = zip("rimdroid workshop=222222 manifest=5", "Mod/About/About.xml", about("a.b"));
        assertTrue(ModImporter.importZip(tagged, mods, "Mod", 1_700_000_000_000L).ok());
        assertTrue(Long.parseLong(marker("Mod").getProperty("installed")) > 1_700_000_000_000L);
    }

    private static String about(String id, String version) {
        return about(id).replace("</ModMetaData>", "<name>CE</name><supportedVersions><li>" + version + "</li></supportedVersions></ModMetaData>");
    }

    @Test public void aVersionForAnotherGameDoesNotReplaceTheWorkingOne() throws IOException {
        write(new File(mods.getParentFile(), "Version.txt"), "1.6.4871 rev598");
        installed("CE", "ce.ce", null);
        write(new File(mods, "CE/About/About.xml"), about("ce.ce", "1.6"));
        File z = zip("rimdroid workshop=222222 manifest=5", "About/About.xml", about("ce.ce", "1.7"));
        ModImporter.Result r = ModImporter.importZip(z, mods, "CE_222222");
        assertEquals(Arrays.asList("CE (1.7)"), r.kept);
        assertTrue(r.imported.isEmpty() && r.errors.isEmpty());
        assertArrayEquals(new String[] { "CE" }, folders());
        assertTrue(new File(mods, "CE/old.txt").isFile());
        assertEquals("5", marker("CE").getProperty("skipped"));

        // One that does support this game goes in as usual.
        File good = zip("rimdroid workshop=222222 manifest=6", "About/About.xml", about("ce.ce", "1.6"));
        assertTrue(ModImporter.importZip(good, mods, "CE_222222").ok());
        assertFalse(new File(mods, "CE/old.txt").exists());
        assertNull(marker("CE").getProperty("skipped"));
    }

    @Test public void aNewModForAnotherGameIsInstalledWithAWarning() throws IOException {
        write(new File(mods.getParentFile(), "Version.txt"), "1.6.4871 rev598");
        File z = zip(null, "CE/About/About.xml", about("ce.ce", "1.7"));
        ModImporter.Result r = ModImporter.importZip(z, mods, "x");
        assertTrue(r.ok());
        assertEquals(Arrays.asList("CE (1.7)"), r.otherVersion);
    }

    private Properties marker(String folder) throws IOException {
        Properties p = new Properties();
        try (java.io.InputStream in = Files.newInputStream(new File(mods, folder + "/" + ModUpdates.MARKER).toPath())) { p.load(in); }
        return p;
    }
}
