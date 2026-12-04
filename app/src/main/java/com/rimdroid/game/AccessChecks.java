package com.rimdroid.game;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * WaylithClr.SkipAccessChecks for mods on RimWorld 1.7. Mods built against "publicized" game
 * assemblies reach private fields and methods of the game directly; Mono never checked, the game's
 * own runtime has that switch, stock .NET throws FieldAccessException / MethodAccessException (VEF's
 * Mod Settings Framework reading ModContentPack.patches failed the whole load, 2026-10-14). Stock
 * .NET does honour {@code [assembly: IgnoresAccessChecksTo("Name")]} on the assembly that reaches in,
 * matched by the attribute's name, so each mod assembly gets one for Assembly-CSharp and for every
 * other non-framework assembly it references. The attribute type itself lives in our startup hook
 * (RimDroidClrHooks): the access check needs only the name, but code that reads an assembly's
 * attributes resolves the type.
 *
 * Changing visibility in the game instead was tried and broke the many mods that look members up by
 * reflection with BindingFlags.NonPublic.
 *
 * The attribute needs new metadata rows (an AssemblyRef to the hooks, a TypeRef, a MemberRef for its
 * constructor, a CustomAttribute row per name) and heap entries, so the metadata is rebuilt with them and placed at
 * the end of the file's last section; the CLI header points to the new copy and nothing else moves
 * (IL, resources and the old metadata stay where they were, tokens keep their numbers). Anything
 * unusual (uncompressed tables, an index that would have to grow, data after the last section) leaves
 * the file as it is.
 */
final class AccessChecks {
    static final String ATTRIBUTE = "IgnoresAccessChecksToAttribute";
    static final String NAMESPACE = "System.Runtime.CompilerServices";
    static final String GAME = "Assembly-CSharp";
    /**
     * The framework assemblies whose private members mods reach (List<T>._items, XmlElement's fields...):
     * the game's runtime skips access checks for the framework too (Adaptive Storage's Fishery reading
     * List<T> internals failed, 2026-10-25). The first one also marks a grant that already has them.
     */
    static final String[] FRAMEWORK = { "System.Private.CoreLib", "System.Private.Xml", "System.Private.Xml.Linq",
            "System.Collections", "System.Linq", "System.Linq.Expressions" };
    /** Defines the attribute (tools/rimworld17/clrhooks/IgnoresAccessChecksTo.cs); loaded at startup. */
    static final String HOOKS = "RimDroidClrHooks";

    private static final int[] TYPE_DEF_OR_REF = { 0x02, 0x01, 0x1b };
    private static final int[] HAS_CONSTANT = { 0x04, 0x08, 0x17 };
    private static final int[] HAS_CUSTOM_ATTRIBUTE = { 0x06, 0x04, 0x01, 0x02, 0x08, 0x09, 0x0a, 0x00, 0x0e,
            0x17, 0x14, 0x11, 0x1a, 0x1b, 0x20, 0x23, 0x26, 0x27, 0x28, 0x2a, 0x2c, 0x2b };
    private static final int[] HAS_FIELD_MARSHAL = { 0x04, 0x08 };
    private static final int[] HAS_DECL_SECURITY = { 0x02, 0x06, 0x20 };
    private static final int[] MEMBER_REF_PARENT = { 0x02, 0x01, 0x1a, 0x06, 0x1b };
    private static final int[] HAS_SEMANTICS = { 0x14, 0x17 };
    private static final int[] METHOD_DEF_OR_REF = { 0x06, 0x0a };
    private static final int[] MEMBER_FORWARDED = { 0x04, 0x06 };
    private static final int[] IMPLEMENTATION = { 0x26, 0x23, 0x27 };
    private static final int[] CUSTOM_ATTRIBUTE_TYPE = { 0x06, 0x0a };   // tags 2 and 3 of 3 bits
    private static final int[] RESOLUTION_SCOPE = { 0x00, 0x1a, 0x23, 0x01 };
    private static final int[] TYPE_OR_METHOD_DEF = { 0x02, 0x06 };
    private static final int ASSEMBLY_PARENT = (1 << 5) | 14;            // HasCustomAttribute: Assembly row 1

    private final byte[] b;
    private int opt, sectionTable, sections, cli, md;
    private final List<String> streamNames = new ArrayList<>();
    private final List<int[]> streams = new ArrayList<>();               // {file offset, size}
    private int tables, strings, stringsSize, blob, blobSize, heapSizes, tableData, si, bi;
    private final int[] rows = new int[64];
    private int[] size;
    private final int[] start = new int[64];

    private AccessChecks(byte[] b) { this.b = b; }

    /** The assembly with the attributes added, or null if it has them already or cannot take them. */
    static byte[] grant(byte[] image) {
        try {
            return new AccessChecks(image).run();
        } catch (RuntimeException e) {
            return null;   // not an assembly, or not one laid out the usual way: left alone
        }
    }

    private byte[] run() {
        parse();
        if (rows[0x20] != 1 || rows[0x23] == 0 || rows[0x01] == 0 || rows[0x0a] == 0 || rows[0x0c] == 0)
            return null;

        // Done already: the attribute's TypeRef, pointing to the hooks assembly that defines it. A first
        // build of this patcher pointed it to the framework, where no such type exists: whatever read
        // the assembly's attributes failed (Harmony's mod could not tell its version, 2026-10-14). Such
        // a file still holds its original metadata, untouched, ahead of ours: the grant is redone on it.
        int scopeCol = width(RESOLUTION_SCOPE, 2, rows);
        for (int r = 0; r < rows[0x01]; r++) {
            int o = start[0x01] + r * size[0x01];
            if (!ATTRIBUTE.equals(string(idx(o + scopeCol, si))) || !NAMESPACE.equals(string(idx(o + scopeCol + si, si))))
                continue;
            int scope = idx(o, scopeCol);
            if ((scope & 3) == 2 && HOOKS.equals(assemblyRefName(scope >> 2)) && hasBlobString(FRAMEWORK[0])) return null;
            return regrant();   // made before the framework names were granted: redone on the original
        }

        // The names to grant, and the hooks assembly's AssemblyRef (added if missing).
        Set<String> targets = new LinkedHashSet<>();
        targets.add(GAME);
        java.util.Collections.addAll(targets, FRAMEWORK);
        boolean unity = false;
        int hooks = 0;
        for (int r = 1; r <= rows[0x23]; r++) {
            String name = assemblyRefName(r);
            String low = name.toLowerCase(Locale.ROOT);
            if (name.equals(HOOKS)) { hooks = r; continue; }
            if (low.equals("mscorlib") || low.equals("netstandard") || low.startsWith("system")
                    || low.startsWith("microsoft.")) continue;
            if (low.startsWith("unityengine") || low.startsWith("unity.")) { unity = true; continue; }
            targets.add(name);
        }
        if (unity) targets.add("UnityStubs");
        boolean newHooksRef = hooks == 0;
        int scope = newHooksRef ? rows[0x23] + 1 : hooks;

        // Heaps: the strings and blobs the new rows point to, after what is there.
        ByteArrayOutputStream s = new ByteArrayOutputStream();
        s.write(b, strings, stringsSize);
        int nameOff = append(s, ATTRIBUTE), nsOff = append(s, NAMESPACE);
        int hooksOff = newHooksRef ? append(s, HOOKS) : 0;
        int ctorOff = findString(".ctor");
        if (ctorOff < 0) ctorOff = append(s, ".ctor");
        pad(s);
        ByteArrayOutputStream bl = new ByteArrayOutputStream();
        bl.write(b, blob, blobSize);
        int sigOff = appendBlob(bl, new byte[] { 0x20, 0x01, 0x01, 0x0e });   // instance void (string)
        List<Integer> valueOffs = new ArrayList<>();
        for (String target : targets) {
            byte[] utf8 = target.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream v = new ByteArrayOutputStream();
            v.write(1); v.write(0);                                        // prolog
            compressed(v, utf8.length); v.write(utf8, 0, utf8.length);     // the name, a SerString
            v.write(0); v.write(0);                                        // no named arguments
            valueOffs.add(appendBlob(bl, v.toByteArray()));
        }
        pad(bl);
        if (si == 2 && s.size() > 0xffff || bi == 2 && bl.size() > 0xffff) return null;   // an index would grow

        int[] newRows = rows.clone();
        if (newHooksRef) newRows[0x23]++;
        newRows[0x01]++;
        newRows[0x0a]++;
        newRows[0x0c] += targets.size();
        if (!Arrays.equals(size, rowSizes(newRows, si, (heapSizes & 2) != 0 ? 4 : 2, bi))) return null;
        int typeRef = rows[0x01] + 1, memberRef = rows[0x0a] + 1;

        // The tables: AssemblyRef, TypeRef and MemberRef rows at their tables' ends, so every token
        // keeps its number; CustomAttribute rows where the order by parent puts them.
        ByteArrayOutputStream t = new ByteArrayOutputStream();
        t.write(b, tables, 24);
        for (int i = 0; i < 64; i++) if (rows[i] > 0) le(t, newRows[i], 4);
        for (int i = 0; i < 64; i++) {
            if (rows[i] == 0) continue;
            int from = start[i], len = rows[i] * size[i];
            if (i == 0x0c) {
                int hasCa = width(HAS_CUSTOM_ATTRIBUTE, 5, rows), at = rows[i];
                for (int r = 0; r < rows[i]; r++)
                    if (idx(from + r * size[i], hasCa) > ASSEMBLY_PARENT) { at = r; break; }
                t.write(b, from, at * size[i]);
                for (int value : valueOffs) {
                    le(t, ASSEMBLY_PARENT, hasCa);
                    le(t, memberRef << 3 | 3, width(CUSTOM_ATTRIBUTE_TYPE, 3, rows));
                    le(t, value, bi);
                }
                t.write(b, from + at * size[i], len - at * size[i]);
                continue;
            }
            t.write(b, from, len);
            if (i == 0x01) {
                le(t, scope << 2 | 2, width(RESOLUTION_SCOPE, 2, rows));      // AssemblyRef
                le(t, nameOff, si);
                le(t, nsOff, si);
            } else if (i == 0x0a) {
                le(t, typeRef << 3 | 1, width(MEMBER_REF_PARENT, 3, rows));  // TypeRef
                le(t, ctorOff, si);
                le(t, sigOff, bi);
            } else if (i == 0x23 && newHooksRef) {
                for (int k = 0; k < 12; k++) t.write(0);                    // version 0.0.0.0, flags
                le(t, 0, bi);                                                // no public key
                le(t, hooksOff, si);
                le(t, 0, si);                                                // neutral culture
                le(t, 0, bi);                                                // no hash
            }
        }
        pad(t);

        // The metadata root with the three new streams in place of the old ones.
        int vlen = u32(md + 12);
        int prefix = 16 + vlen + 2;
        int headers = prefix + 2;
        for (String name : streamNames) headers += 8 + ((name.length() + 4) & ~3);
        ByteArrayOutputStream root = new ByteArrayOutputStream();
        root.write(b, md, prefix);
        le(root, streamNames.size(), 2);
        byte[][] data = new byte[streamNames.size()][];
        for (int i = 0; i < data.length; i++) {
            String name = streamNames.get(i);
            data[i] = name.equals("#~") ? t.toByteArray() : name.equals("#Strings") ? s.toByteArray()
                    : name.equals("#Blob") ? bl.toByteArray()
                    : Arrays.copyOfRange(b, streams.get(i)[0], streams.get(i)[0] + streams.get(i)[1]);
        }
        int off = (headers + 3) & ~3;
        for (int i = 0; i < data.length; i++) {
            le(root, off, 4);
            le(root, data[i].length, 4);
            byte[] name = streamNames.get(i).getBytes(StandardCharsets.US_ASCII);
            root.write(name, 0, name.length);
            for (int k = name.length; k < ((name.length + 4) & ~3); k++) root.write(0);
            off += (data[i].length + 3) & ~3;
        }
        while (root.size() < ((headers + 3) & ~3)) root.write(0);
        for (byte[] d : data) { root.write(d, 0, d.length); while ((root.size() & 3) != 0) root.write(0); }
        byte[] newMd = root.toByteArray();

        int[] where = new int[1];
        byte[] out = appendToLastSection(newMd, where);
        if (out == null) return null;
        put32(out, cli + 8, where[0]);
        put32(out, cli + 12, newMd.length);
        return out;
    }

    // =============================================================================================
    // Injected fields ([Waylith.Injection.InjectedField], RimWorld 1.7)
    // =============================================================================================

    static final String INJECTED_ATTRIBUTE = "InjectedFieldAttribute", INJECTED_NAMESPACE = "Waylith.Injection";
    /** The value store in the hooks (tools/rimworld17/clrhooks/InjectedFields.cs). */
    static final String STORE_NAMESPACE = "RimDroid", STORE_TYPE = "InjectedFields";

    /**
     * Gives every empty accessor of an injected field a body (2026-12-02). A mod declares
     * {@code [InjectedField] static extern ref T F(this Target t)} (or a getter {@code T F(Target)},
     * or a setter {@code void F(Target, T)}), and the game's own runtime adds the field to Target and
     * fills the accessor in. Stock .NET does neither, so every call threw BadImageFormatException:
     * VEF's pawn scaling failed on every pawn, every frame, and a save failed to load.
     *
     * Each accessor gets a tiny IL body that calls RimDroid.InjectedFields.Ref / Get / Set in the
     * hooks with the target, its own function pointer (the key of its value table), the initializer's
     * function pointer or zero, and the initializer's arity. New metadata rows (the hooks' AssemblyRef
     * if missing, a TypeRef, up to three generic MemberRefs, one MethodSpec per accessor) are added at
     * their tables' ends, so no token moves; the metadata copy and the bodies go to the end of the last
     * section, as for {@link #grant}. Left as they are: accessors on generic types or methods, ones with
     * a constant Default (only an initializer is supported), targets that are not classes, and
     * properties. Returns null when nothing changes (none, or all done already: a done accessor has a
     * body).
     */
    static byte[] injectFields(byte[] image) {
        try {
            return new AccessChecks(image).injectRun();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** What one accessor becomes. */
    private static final class Accessor {
        int method;          // MethodDef row
        int key;             // MethodDef row whose function pointer keys the value table (getter and setter share)
        int init;            // MethodDef row of the initializer, 0 for none
        int initArity;
        int kind;            // 0 ref getter, 1 getter, 2 setter
        byte[] owner, value; // type signatures
        int specRow;         // the MethodSpec row made for it
        int variant;         // 0 initializer (Ref/Get/Set), 1 constant default (RefD/GetD/SetD), 2 component (RefC/GetC)
        byte[] constant;     // variant 1: the IL that pushes the default
    }

    /** Prepatcher's attributes on one method (namespace Prepatcher, from 0PrepatcherAPI.dll). */
    private static final class PrepatcherInfo {
        boolean field, inject, badDefault;
        String init;
        byte[] constant;     // IL pushing the [DefaultValue], typed later against the field
        int defaultTag;      // its element type in the attribute blob, 0 for none
        long defaultBits;
    }

    static final String PREPATCHER_NS = "Prepatcher";

    private byte[] injectRun() {
        parse();
        if (rows[0x06] == 0 || rows[0x0c] == 0 || rows[0x0a] == 0 || rows[0x01] == 0) return null;
        int hasCa = width(HAS_CUSTOM_ATTRIBUTE, 5, rows), caType = width(CUSTOM_ATTRIBUTE_TYPE, 3, rows);
        int mrp = width(MEMBER_REF_PARENT, 3, rows), rs = width(RESOLUTION_SCOPE, 2, rows);
        List<Accessor> list = new ArrayList<>();
        java.util.Map<Integer, PrepatcherInfo> prepatcher = new java.util.TreeMap<>();
        for (int r = 0; r < rows[0x0c]; r++) {
            int o = start[0x0c] + r * size[0x0c];
            int parent = idx(o, hasCa), type = idx(o + hasCa, caType), value = idx(o + hasCa + caType, bi);
            if ((parent & 31) != 0 && (parent & 31) != 9) continue;            // on a MethodDef or a Property
            if ((type & 7) != 3) continue;                                     // a MemberRef ctor
            int mr = start[0x0a] + ((type >> 3) - 1) * size[0x0a];
            int cls = idx(mr, mrp);
            if ((cls & 7) != 1) continue;                                      // of a TypeRef
            int tr = start[0x01] + ((cls >> 3) - 1) * size[0x01];
            String attrName = string(idx(tr + rs, si)), attrNs = string(idx(tr + rs + si, si));
            if (PREPATCHER_NS.equals(attrNs) && (parent & 31) == 0) {
                prepatcherAttribute(prepatcher.computeIfAbsent(parent >> 5, k -> new PrepatcherInfo()), attrName, value);
                continue;
            }
            if (!INJECTED_ATTRIBUTE.equals(attrName) || !INJECTED_NAMESPACE.equals(attrNs)) continue;
            String[] init = attributeInit(value);
            if (init == null) continue;                                        // a constant Default: not supported
            if ((parent & 31) == 0) {
                int row = parent >> 5;
                Accessor a = accessor(row, row, init[0], methodRange(row), -1);
                if (a != null) list.add(a);
            } else {
                extensionProperty(parent >> 5, init[0], list);
            }
        }
        for (java.util.Map.Entry<Integer, PrepatcherInfo> e : prepatcher.entrySet()) {
            PrepatcherInfo info = e.getValue();
            if (!info.field || info.badDefault) continue;
            int row = e.getKey();
            Accessor a = accessor(row, row, info.init, methodRange(row), -1);
            if (a == null) continue;
            if (info.inject) {
                if (a.kind == 2 || info.init != null) continue;                // a component field is read, not set
                a.variant = 2;
            } else if (info.defaultTag != 0) {
                if (info.init != null) continue;
                a.constant = constantFor(a.value, info.defaultTag, info.defaultBits);
                if (a.constant == null) continue;                              // not a primitive field: left alone
                a.variant = 1;
            }
            list.add(a);
        }
        if (list.isEmpty()) return null;

        // Existing pieces: the hooks' AssemblyRef (AccessChecks.grant adds it), the store's TypeRef.
        int hooks = 0;
        for (int r = 1; r <= rows[0x23]; r++) if (HOOKS.equals(assemblyRefName(r))) hooks = r;
        boolean newHooksRef = hooks == 0;
        int scope = newHooksRef ? rows[0x23] + 1 : hooks;

        ByteArrayOutputStream s = new ByteArrayOutputStream();
        s.write(b, strings, stringsSize);
        int nsOff = append(s, STORE_NAMESPACE), typeOff = append(s, STORE_TYPE);
        int hooksOff = newHooksRef ? append(s, HOOKS) : 0;
        String[] names = { "Ref", "Get", "Set", "RefD", "GetD", "SetD", "RefC", "GetC" };
        int[] nameOff = new int[names.length];
        for (int k = 0; k < names.length; k++) nameOff[k] = append(s, names[k]);
        pad(s);
        ByteArrayOutputStream bl = new ByteArrayOutputStream();
        bl.write(b, blob, blobSize);
        // generic<2> static: Ref  ref !!1 (!!0, native int, native int, int32)
        //                    Get  !!1     (!!0, native int, native int, int32)
        //                    Set  void    (!!0, !!1, native int, native int, int32)
        //                    RefD ref !!1 (!!0, native int, !!1)        GetD !!1 (!!0, native int, !!1)
        //                    SetD void    (!!0, !!1, native int, !!1)
        //                    RefC ref !!1 (!!0, native int)             GetC !!1 (!!0, native int)
        byte[][] sigs = {
                { 0x10, 2, 4, 0x10, 0x1e, 1, 0x1e, 0, 0x18, 0x18, 0x08 },
                { 0x10, 2, 4, 0x1e, 1, 0x1e, 0, 0x18, 0x18, 0x08 },
                { 0x10, 2, 5, 0x01, 0x1e, 0, 0x1e, 1, 0x18, 0x18, 0x08 },
                { 0x10, 2, 3, 0x10, 0x1e, 1, 0x1e, 0, 0x18, 0x1e, 1 },
                { 0x10, 2, 3, 0x1e, 1, 0x1e, 0, 0x18, 0x1e, 1 },
                { 0x10, 2, 4, 0x01, 0x1e, 0, 0x1e, 1, 0x18, 0x1e, 1 },
                { 0x10, 2, 2, 0x10, 0x1e, 1, 0x1e, 0, 0x18 },
                { 0x10, 2, 2, 0x1e, 1, 0x1e, 0, 0x18 } };
        int[] sigOff = new int[sigs.length];
        for (int k = 0; k < sigs.length; k++) sigOff[k] = appendBlob(bl, sigs[k]);
        int[] instOff = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Accessor a = list.get(i);
            ByteArrayOutputStream inst = new ByteArrayOutputStream();
            inst.write(0x0a); inst.write(2);
            inst.write(a.owner, 0, a.owner.length);
            inst.write(a.value, 0, a.value.length);
            instOff[i] = appendBlob(bl, inst.toByteArray());
        }
        pad(bl);
        if (si == 2 && s.size() > 0xffff || bi == 2 && bl.size() > 0xffff) return null;   // an index would grow

        int[] newRows = rows.clone();
        if (newHooksRef) newRows[0x23]++;
        newRows[0x01]++;
        newRows[0x0a] += names.length;
        newRows[0x2b] += list.size();
        int[] newSize = rowSizes(newRows, si, (heapSizes & 2) != 0 ? 4 : 2, bi);
        for (int i = 0; i < 64; i++) if (rows[i] > 0 && newSize[i] != size[i]) return null;   // a coded index would grow
        int typeRef = rows[0x01] + 1, memberRef0 = rows[0x0a] + 1;
        for (int i = 0; i < list.size(); i++) list.get(i).specRow = rows[0x2b] + 1 + i;

        // The tables. MethodDef rows keep their place; their RVAs are set once the bodies have one.
        long valid = u32(tables + 8) & 0xffffffffL | (long) u32(tables + 12) << 32;
        valid |= 1L << 0x2b;
        if (newHooksRef) valid |= 1L << 0x23;
        ByteArrayOutputStream t = new ByteArrayOutputStream();
        t.write(b, tables, 8);
        le(t, (int) valid, 4); le(t, (int) (valid >>> 32), 4);
        t.write(b, tables + 16, 8);
        for (int i = 0; i < 64; i++) if (newRows[i] > 0) le(t, newRows[i], 4);
        int methodTableAt = -1;
        for (int i = 0; i < 64; i++) {
            if (newRows[i] == 0) continue;
            if (i == 0x06) methodTableAt = t.size();
            if (rows[i] > 0) t.write(b, start[i], rows[i] * size[i]);
            if (i == 0x01) {
                le(t, scope << 2 | 2, width(RESOLUTION_SCOPE, 2, newRows));   // AssemblyRef
                le(t, typeOff, si);
                le(t, nsOff, si);
            } else if (i == 0x0a) {
                for (int k = 0; k < names.length; k++) {
                    le(t, typeRef << 3 | 1, width(MEMBER_REF_PARENT, 3, newRows));   // TypeRef
                    le(t, nameOff[k], si);
                    le(t, sigOff[k], bi);
                }
            } else if (i == 0x2b) {
                for (int k = 0; k < list.size(); k++) {
                    le(t, (memberRef0 + list.get(k).variant * 3 + list.get(k).kind) << 1 | 1, width(METHOD_DEF_OR_REF, 1, newRows));
                    le(t, instOff[k], bi);
                }
            } else if (i == 0x23 && newHooksRef) {
                for (int k = 0; k < 12; k++) t.write(0);                        // version 0.0.0.0, flags
                le(t, 0, bi);
                le(t, hooksOff, si);
                le(t, 0, si);
                le(t, 0, bi);
            }
        }
        pad(t);
        byte[] tbl = t.toByteArray();

        // The metadata root, then the bodies right after it.
        int vlen = u32(md + 12);
        int prefix = 16 + vlen + 2;
        int headers = prefix + 2;
        for (String name : streamNames) headers += 8 + ((name.length() + 4) & ~3);
        ByteArrayOutputStream root = new ByteArrayOutputStream();
        root.write(b, md, prefix);
        le(root, streamNames.size(), 2);
        byte[][] data = new byte[streamNames.size()][];
        int tablesInRoot = -1;
        int off = (headers + 3) & ~3;
        for (int i = 0; i < data.length; i++) {
            String name = streamNames.get(i);
            data[i] = name.equals("#~") ? tbl : name.equals("#Strings") ? s.toByteArray()
                    : name.equals("#Blob") ? bl.toByteArray()
                    : Arrays.copyOfRange(b, streams.get(i)[0], streams.get(i)[0] + streams.get(i)[1]);
            if (name.equals("#~")) tablesInRoot = off;
            le(root, off, 4);
            le(root, data[i].length, 4);
            byte[] nb = name.getBytes(StandardCharsets.US_ASCII);
            root.write(nb, 0, nb.length);
            for (int k = nb.length; k < ((nb.length + 4) & ~3); k++) root.write(0);
            off += (data[i].length + 3) & ~3;
        }
        while (root.size() < ((headers + 3) & ~3)) root.write(0);
        for (byte[] d : data) { root.write(d, 0, d.length); while ((root.size() & 3) != 0) root.write(0); }
        int mdLength = root.size();
        int[] bodyAt = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Accessor a = list.get(i);
            ByteArrayOutputStream il = new ByteArrayOutputStream();
            il.write(0x02);                                                   // ldarg.0: the target
            if (a.kind == 2) il.write(0x03);                                  // ldarg.1: the value
            il.write(0xfe); il.write(0x06); le(il, 0x06000000 | a.key, 4);    // ldftn the key accessor
            if (a.variant == 1) {
                il.write(a.constant, 0, a.constant.length);                   // the default
            } else if (a.variant == 0) {
                if (a.init != 0) { il.write(0xfe); il.write(0x06); le(il, 0x06000000 | a.init, 4); }   // ldftn init
                else { il.write(0x16); il.write(0xd3); }                     // ldc.i4.0; conv.i
                il.write(a.initArity == 1 ? 0x17 : 0x16);                    // ldc.i4.1 / ldc.i4.0
            }
            il.write(0x28); le(il, 0x2b000000 | a.specRow, 4);               // call the store
            il.write(0x2a);                                                   // ret
            byte[] code = il.toByteArray();
            bodyAt[i] = root.size();
            root.write(code.length << 2 | 2);                                 // tiny header
            root.write(code, 0, code.length);
        }
        byte[] newMd = root.toByteArray();
        int base = nextAppendRva();
        for (int i = 0; i < list.size(); i++) {
            int rowAt = tablesInRoot + methodTableAt + (list.get(i).method - 1) * size[0x06];
            put32(newMd, rowAt, base + bodyAt[i]);                           // the MethodDef's RVA
        }
        int[] where = new int[1];
        byte[] out = appendToLastSection(newMd, where);
        if (out == null || where[0] != base) return null;
        put32(out, cli + 8, where[0]);
        put32(out, cli + 12, mdLength);
        return out;
    }

    /**
     * One Prepatcher attribute on a method: [PrepatcherField], [ValueInitializer("Method")] (a fixed
     * string argument), [DefaultValue(constant)] (a fixed object argument: an element type, then the
     * value) or [InjectComponent]. A default that is not a plain number or bool is marked bad.
     */
    private void prepatcherAttribute(PrepatcherInfo info, String name, int valueBlob) {
        int p = blobData(valueBlob);
        switch (name) {
            case "PrepatcherFieldAttribute": info.field = true; return;
            case "InjectComponentAttribute": info.inject = true; return;
            case "ValueInitializerAttribute":
                if (u16(p) == 1) info.init = serString(p + 2);
                return;
            case "DefaultValueAttribute": {
                if (u16(p) != 1) { info.badDefault = true; return; }
                int tag = b[p + 2] & 0xff, v = p + 3;
                long bits;
                switch (tag) {
                    case 0x02: case 0x04: case 0x05: bits = b[v]; if (tag != 0x04) bits &= 0xff; break;
                    case 0x03: case 0x07: bits = u16(v); break;
                    case 0x06: bits = (short) u16(v); break;
                    case 0x08: case 0x0c: bits = u32(v); break;
                    case 0x09: bits = u32(v) & 0xffffffffL; break;
                    case 0x0a: case 0x0b: case 0x0d: bits = (u32(v) & 0xffffffffL) | (long) u32(v + 4) << 32; break;
                    default: info.badDefault = true; return;                    // a string, an enum, null...
                }
                info.defaultTag = tag;
                info.defaultBits = bits;
                return;
            }
            default:
        }
    }

    /** IL pushing the default as the field's own primitive type (a number given for a float, say); null if
     *  the field is not a primitive. */
    private static byte[] constantFor(byte[] fieldType, int tag, long bits) {
        if (fieldType.length != 1) return null;
        int ft = fieldType[0] & 0xff;
        boolean fromFloat = tag == 0x0c || tag == 0x0d;
        double d = tag == 0x0c ? Float.intBitsToFloat((int) bits) : tag == 0x0d ? Double.longBitsToDouble(bits) : (double) bits;
        long l = fromFloat ? (long) d : bits;
        ByteArrayOutputStream c = new ByteArrayOutputStream();
        switch (ft) {
            case 0x02: case 0x03: case 0x04: case 0x05: case 0x06: case 0x07: case 0x08: case 0x09:
                c.write(0x20); le(c, (int) l, 4); return c.toByteArray();       // ldc.i4
            case 0x0a: case 0x0b:
                c.write(0x21); le(c, (int) l, 4); le(c, (int) (l >>> 32), 4); return c.toByteArray();   // ldc.i8
            case 0x0c:
                c.write(0x22); le(c, Float.floatToIntBits((float) d), 4); return c.toByteArray();       // ldc.r4
            case 0x0d: {
                long db = Double.doubleToLongBits(d);
                c.write(0x23); le(c, (int) db, 4); le(c, (int) (db >>> 32), 4); return c.toByteArray(); // ldc.r8
            }
            default:
                return null;
        }
    }

    /** {Initializer or null} from an [InjectedField] value blob; null when it sets a constant Default. */
    private String[] attributeInit(int valueBlob) {
        String init = null;
        int p = blobData(valueBlob), end = p + blobLength(valueBlob);
        if (u16(p) != 1) return null;
        p += 2;
        int named = u16(p); p += 2;
        for (int k = 0; k < named; k++) {
            int kind = b[p++] & 0xff, ft = b[p++] & 0xff;
            if (kind != 0x54 && kind != 0x53) return null;
            if (ft != 0x0e) return null;                                       // Default (object): not supported
            String name = serString(p); p = serEnd(p);
            String v = serString(p); p = serEnd(p);
            if ("Initializer".equals(name)) init = v;
            if (p > end) return null;
        }
        return new String[] { init };
    }

    /**
     * A C# 14 extension property marked [InjectedField] (VEF's {@code extension(Thing t) { CompAnimalGenes
     * AnimalGenes { get; set; } }}): the property sits on a compiler-made skeleton type nested in the
     * static class, and the code that runs is that class's static {@code get_Name(T)} / {@code
     * set_Name(T, value)}, whose bodies just throw "not injected" until the game replaces them. Both
     * get a body, sharing one value table (keyed by the getter), as the game's one field.
     */
    private void extensionProperty(int prop, String init, List<Accessor> out) {
        if (rows[0x15] == 0 || rows[0x17] == 0) return;
        int w02 = simple(0x02, rows), w17 = simple(0x17, rows);
        int owner = 0;
        for (int r = 0; r < rows[0x15]; r++) {
            int o = start[0x15] + r * size[0x15];
            int first = idx(o + w02, w17);
            int next = r + 1 < rows[0x15] ? idx(start[0x15] + (r + 1) * size[0x15] + w02, w17) : rows[0x17] + 1;
            if (prop >= first && prop < next) { owner = idx(o, w02); break; }
        }
        if (owner == 0) return;
        int host = owner;
        if (typeName(owner).startsWith("<")) host = enclosing(owner);         // the extension skeleton
        if (host == 0) return;
        String name = string(idx(start[0x17] + (prop - 1) * size[0x17] + 2, si));
        int[] range = methodRange(firstMethodOf(host));
        int getter = 0, setter = 0;
        for (int m = range[0]; m < range[1]; m++) {
            int mo = start[0x06] + (m - 1) * size[0x06];
            if ((u16(mo + 6) & 0x0010) == 0) continue;                         // static
            String n = string(idx(mo + 8, si));
            if (n.equals("get_" + name)) getter = m;
            else if (n.equals("set_" + name)) setter = m;
        }
        if (getter == 0) return;
        Accessor g = accessor(getter, getter, init, range, -1);
        Accessor st = setter != 0 ? accessor(setter, getter, init, range, 2) : null;
        if (g == null || setter != 0 && st == null) return;                   // both or neither
        out.add(g);
        if (st != null) out.add(st);
    }

    private String typeName(int typeDef) { return string(idx(start[0x02] + (typeDef - 1) * size[0x02] + 4, si)); }

    private int enclosing(int typeDef) {
        int w = simple(0x02, rows);
        for (int r = 0; r < rows[0x29]; r++) {
            int o = start[0x29] + r * size[0x29];
            if (idx(o, w) == typeDef) return idx(o + w, w);
        }
        return 0;
    }

    /** The type's MethodList (its first MethodDef row), for {@link #methodRange}. */
    private int firstMethodOf(int typeDef) {
        int col = 4 + si * 2 + width(TYPE_DEF_OR_REF, 2, rows) + simple(0x04, rows);
        return idx(start[0x02] + (typeDef - 1) * size[0x02] + col, simple(0x06, rows));
    }

    /** One of our bodies already (a tiny header, then ldarg.0 [ldarg.1] ldftn). */
    private boolean isOurBody(int rva) {
        try {
            int at = offset(rva);
            if ((b[at] & 3) != 2) return false;
            int p = at + 1;
            if ((b[p] & 0xff) != 0x02) return false;
            p++;
            if ((b[p] & 0xff) == 0x03) p++;
            return (b[p] & 0xff) == 0xfe && (b[p + 1] & 0xff) == 0x06;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * The accessor on MethodDef {@code row} (keyed by {@code key}; the initializer looked up in
     * {@code hostRange}), or null if it is not one we do. {@code want} is the kind it must be, or -1.
     */
    private Accessor accessor(int row, int key, String init, int[] hostRange, int want) {
        int o = start[0x06] + (row - 1) * size[0x06];
        int rva = u32(o);
        if (rva != 0 && isOurBody(rva)) return null;                          // done already
        int impl = u16(o + 4), flags = u16(o + 6);
        if ((flags & 0x0010) == 0 || (flags & 0x2000) != 0 || (impl & 0x1003) != 0) return null;   // static, not PInvoke, IL
        // The signature.
        int sig = idx(o + 8 + si, bi);
        int q = blobData(sig);
        int cc = b[q++] & 0xff;
        if (cc != 0x00) return null;                                           // default, static, not generic
        int[] n = new int[1];
        q = uncompress(q, n);
        int params = n[0];
        int retStart = skipMods(q), retEnd = typeEnd(retStart);
        Accessor a = new Accessor();
        a.method = row;
        a.key = key;
        int p0 = retEnd, p0End = typeEnd(skipMods(p0));
        a.owner = Arrays.copyOfRange(b, skipMods(p0), p0End);
        if (!isClass(a.owner)) return null;
        if ((b[retStart] & 0xff) == 0x10 && params == 1) {                     // ref T F(Target)
            a.kind = 0;
            a.value = Arrays.copyOfRange(b, retStart + 1, retEnd);
        } else if ((b[retStart] & 0xff) != 0x01 && params == 1) {               // T F(Target)
            a.kind = 1;
            a.value = Arrays.copyOfRange(b, retStart, retEnd);
        } else if ((b[retStart] & 0xff) == 0x01 && params == 2) {               // void F(Target, T)
            a.kind = 2;
            int p1 = skipMods(p0End);
            if ((b[p1] & 0xff) == 0x10) return null;
            a.value = Arrays.copyOfRange(b, p1, typeEnd(p1));
        } else {
            return null;
        }
        if (want >= 0 && a.kind != want) return null;
        if (hasGenericParam(a.owner) || hasGenericParam(a.value)) return null;
        if (init != null) {
            int[] range = hostRange;
            for (int m = range[0]; m < range[1]; m++) {
                int mo = start[0x06] + (m - 1) * size[0x06];
                if (!init.equals(string(idx(mo + 8, si))) || (u16(mo + 6) & 0x0010) == 0) continue;
                int ms = blobData(idx(mo + 8 + si, bi));
                if ((b[ms] & 0xff) != 0x00) return null;                        // a generic initializer
                int[] pc = new int[1];
                uncompress(ms + 1, pc);
                if (pc[0] > 1) return null;
                a.init = m;
                a.initArity = pc[0];
                break;
            }
            if (a.init == 0) return null;                                       // the game would refuse it too
        }
        return a;
    }

    /** MethodDef rows [first, end) of the type that declares {@code row}. */
    private int[] methodRange(int row) {
        int col = 4 + si * 2 + width(TYPE_DEF_OR_REF, 2, rows) + simple(0x04, rows);
        int w = simple(0x06, rows), first = 1, end = rows[0x06] + 1;
        for (int r = 0; r < rows[0x02]; r++) {
            int list = idx(start[0x02] + r * size[0x02] + col, w);
            int next = r + 1 < rows[0x02] ? idx(start[0x02] + (r + 1) * size[0x02] + col, w) : rows[0x06] + 1;
            if (row >= list && row < next) { first = list; end = next; break; }
        }
        return new int[] { first, end };
    }

    private static boolean isClass(byte[] type) {
        int e = type[0] & 0xff;
        return e == 0x12 || e == 0x0e || e == 0x1c || e == 0x1d || e == 0x14 || (e == 0x15 && (type[1] & 0xff) == 0x12);
    }

    /** VAR / MVAR anywhere in a type signature (a generic parameter). */
    private boolean hasGenericParam(byte[] type) {
        for (int i = 0; i < type.length; i++) {
            int e = type[i] & 0xff;
            if (e == 0x13 || e == 0x1e) return true;
            if (e == 0x11 || e == 0x12 || e == 0x1f || e == 0x20) {           // a token follows: skip it
                int[] n = new int[1];
                i = uncompressIn(type, i + 1, n) - 1;
            }
        }
        return false;
    }

    private int skipMods(int p) {
        while ((b[p] & 0xff) == 0x1f || (b[p] & 0xff) == 0x20) { int[] n = new int[1]; p = uncompress(p + 1, n); }
        return p;
    }

    /** The end of the type signature at {@code p} (ECMA-335 II.23.2.12). */
    private int typeEnd(int p) {
        int e = b[p] & 0xff;
        int[] n = new int[1];
        switch (e) {
            case 0x01: case 0x02: case 0x03: case 0x04: case 0x05: case 0x06: case 0x07: case 0x08:
            case 0x09: case 0x0a: case 0x0b: case 0x0c: case 0x0d: case 0x0e: case 0x16: case 0x18:
            case 0x19: case 0x1c:
                return p + 1;
            case 0x11: case 0x12:                                               // VALUETYPE / CLASS token
            case 0x13: case 0x1e:                                               // VAR / MVAR number
                return uncompress(p + 1, n);
            case 0x0f: case 0x10: case 0x1d:                                    // PTR / BYREF / SZARRAY
                return typeEnd(skipMods(p + 1));
            case 0x1f: case 0x20:
                return typeEnd(skipMods(p));
            case 0x15: {                                                        // GENERICINST
                int q = uncompress(p + 2, n);
                q = uncompress(q, n);
                int count = n[0];
                for (int i = 0; i < count; i++) q = typeEnd(skipMods(q));
                return q;
            }
            case 0x14: {                                                        // ARRAY
                int q = typeEnd(p + 1);
                q = uncompress(q, n);                                           // rank
                q = uncompress(q, n);
                for (int i = n[0]; i > 0; i--) q = uncompress(q, new int[1]);   // sizes
                q = uncompress(q, n);
                for (int i = n[0]; i > 0; i--) q = uncompress(q, new int[1]);   // lower bounds
                return q;
            }
            default:
                throw new IllegalStateException("signature element " + e);
        }
    }

    private int blobLength(int index) { int[] n = new int[1]; uncompress(blob + index, n); return n[0]; }
    private int blobData(int index) { return uncompress(blob + index, new int[1]); }

    private int uncompress(int p, int[] out) { return uncompressIn(b, p, out); }

    private static int uncompressIn(byte[] a, int p, int[] out) {
        int x = a[p] & 0xff;
        if ((x & 0x80) == 0) { out[0] = x; return p + 1; }
        if ((x & 0x40) == 0) { out[0] = (x & 0x3f) << 8 | (a[p + 1] & 0xff); return p + 2; }
        out[0] = (x & 0x1f) << 24 | (a[p + 1] & 0xff) << 16 | (a[p + 2] & 0xff) << 8 | (a[p + 3] & 0xff);
        return p + 4;
    }

    private String serString(int p) {
        if ((b[p] & 0xff) == 0xff) return null;
        int[] n = new int[1];
        int q = uncompress(p, n);
        return new String(b, q, n[0], StandardCharsets.UTF_8);
    }

    private int serEnd(int p) {
        if ((b[p] & 0xff) == 0xff) return p + 1;
        int[] n = new int[1];
        int q = uncompress(p, n);
        return q + n[0];
    }

    // =============================================================================================
    // Mono-only runtime members (RimWorld 1.7's own runtime keeps them; stock .NET does not)
    // =============================================================================================

    static final String JIT_HELPERS = "JitHelpers", JIT_HELPERS_NS = "System.Runtime.CompilerServices", UNSAFE = "Unsafe";

    /**
     * Mods built against Mono's corlib call members the game's own runtime (WaylithClr) still has and
     * stock .NET lacks: {@code System.Array.UnsafeLoad<T>(T[], int)} / {@code UnsafeStore} and the type
     * {@code System.Runtime.CompilerServices.JitHelpers} (UnsafeEnumCast). Adaptive Storage Framework's
     * 1.6 assembly on 1.7 threw MissingMethodException in its drawing and drop-pod prefixes, and a new
     * colony had no pawns (2026-12-02). The hooks define JitHelpers with all four
     * (tools/rimworld17/clrhooks/MonoCompat.cs): the mod's JitHelpers TypeRef gets the hooks as its
     * resolution scope (one is added when the mod has none), and the Array MemberRefs move onto it,
     * names and signatures unchanged. Its publicized {@code System.Runtime.CompilerServices.Unsafe}
     * TypeRef (scope mscorlib; the .NET mscorlib facade does not forward it, so storing an item threw
     * TypeLoadException and stored items went invisible, 2026-12-04) also gets the hooks as its scope:
     * they forward Unsafe to System.Runtime, whose methods have the same signatures as Mono's.
     * In place when the TypeRef and the hooks' AssemblyRef exist,
     * else the metadata is rebuilt as for {@link #grant}. Null when nothing changes.
     */
    static byte[] monoCompat(byte[] image) {
        try {
            return new AccessChecks(image).monoCompatRun();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private byte[] monoCompatRun() {
        parse();
        if (rows[0x01] == 0 || rows[0x0a] == 0 || rows[0x23] == 0) return null;
        int rs = width(RESOLUTION_SCOPE, 2, rows), mrp = width(MEMBER_REF_PARENT, 3, rows);
        int array = 0, jit = 0, unsafeRef = 0;
        for (int r = 1; r <= rows[0x01]; r++) {
            int o = start[0x01] + (r - 1) * size[0x01];
            String name = string(idx(o + rs, si)), ns = string(idx(o + rs + si, si));
            if (name.equals("Array") && ns.equals("System")) array = r;
            else if (name.equals(JIT_HELPERS) && ns.equals(JIT_HELPERS_NS)) jit = r;
            else if (name.equals(UNSAFE) && ns.equals(JIT_HELPERS_NS)
                    && (idx(o, rs) & 3) == 2 && "mscorlib".equals(assemblyRefName(idx(o, rs) >> 2))) unsafeRef = r;
        }
        List<Integer> refs = new ArrayList<>();
        if (array != 0) for (int m = 1; m <= rows[0x0a]; m++) {
            int o = start[0x0a] + (m - 1) * size[0x0a];
            if (idx(o, mrp) != (array << 3 | 1)) continue;
            String n = string(idx(o + mrp, si));
            if (n.equals("UnsafeLoad") || n.equals("UnsafeStore")) refs.add(m);
        }
        int hooks = 0;
        for (int r = 1; r <= rows[0x23]; r++) if (HOOKS.equals(assemblyRefName(r))) hooks = r;
        boolean jitDone = jit != 0 && hooks != 0 && idx(start[0x01] + (jit - 1) * size[0x01], rs) == (hooks << 2 | 2);
        // A mscorlib-scoped Unsafe TypeRef is redirected on every run until it points at the hooks
        // (the check above only matches mscorlib, so a redirected one is no longer found).
        if (refs.isEmpty() && (jit == 0 || jitDone) && unsafeRef == 0) return null;

        boolean newHooks = hooks == 0, newJit = jit == 0 && !refs.isEmpty();
        int hooksRow = newHooks ? rows[0x23] + 1 : hooks, jitRow = newJit ? rows[0x01] + 1 : jit;
        int[] newRows = rows.clone();
        if (newHooks) newRows[0x23]++;
        if (newJit) newRows[0x01]++;
        int[] newSize = rowSizes(newRows, si, (heapSizes & 2) != 0 ? 4 : 2, bi);
        for (int i = 0; i < 64; i++) if (rows[i] > 0 && newSize[i] != size[i]) return null;   // a coded index would grow

        // The edits to existing rows, on a copy (in place when nothing is added).
        byte[] bb = b.clone();
        if (jit != 0) putIdx(bb, start[0x01] + (jit - 1) * size[0x01], rs, hooksRow << 2 | 2);
        if (unsafeRef != 0) putIdx(bb, start[0x01] + (unsafeRef - 1) * size[0x01], rs, hooksRow << 2 | 2);
        for (int m : refs) putIdx(bb, start[0x0a] + (m - 1) * size[0x0a], mrp, jitRow << 3 | 1);
        if (!newHooks && !newJit) return bb;

        ByteArrayOutputStream s = new ByteArrayOutputStream();
        s.write(b, strings, stringsSize);
        int hooksOff = newHooks ? append(s, HOOKS) : 0;
        int jitName = 0, jitNs = 0;
        if (newJit) {
            jitName = findString(JIT_HELPERS);
            if (jitName < 0) jitName = append(s, JIT_HELPERS);
            jitNs = findString(JIT_HELPERS_NS);
            if (jitNs < 0) jitNs = append(s, JIT_HELPERS_NS);
        }
        pad(s);
        if (si == 2 && s.size() > 0xffff) return null;
        ByteArrayOutputStream t = new ByteArrayOutputStream();
        t.write(bb, tables, 24);
        for (int i = 0; i < 64; i++) if (rows[i] > 0) le(t, newRows[i], 4);
        for (int i = 0; i < 64; i++) {
            if (rows[i] == 0) continue;
            t.write(bb, start[i], rows[i] * size[i]);
            if (i == 0x01 && newJit) {
                le(t, hooksRow << 2 | 2, rs);
                le(t, jitName, si);
                le(t, jitNs, si);
            } else if (i == 0x23 && newHooks) {
                for (int k = 0; k < 12; k++) t.write(0);
                le(t, 0, bi);
                le(t, hooksOff, si);
                le(t, 0, si);
                le(t, 0, bi);
            }
        }
        pad(t);
        int vlen = u32(md + 12);
        int prefix = 16 + vlen + 2;
        int headers = prefix + 2;
        for (String name : streamNames) headers += 8 + ((name.length() + 4) & ~3);
        ByteArrayOutputStream root = new ByteArrayOutputStream();
        root.write(b, md, prefix);
        le(root, streamNames.size(), 2);
        byte[][] data = new byte[streamNames.size()][];
        int off = (headers + 3) & ~3;
        for (int i = 0; i < data.length; i++) {
            String name = streamNames.get(i);
            data[i] = name.equals("#~") ? t.toByteArray() : name.equals("#Strings") ? s.toByteArray()
                    : Arrays.copyOfRange(b, streams.get(i)[0], streams.get(i)[0] + streams.get(i)[1]);
            le(root, off, 4);
            le(root, data[i].length, 4);
            byte[] nb = name.getBytes(StandardCharsets.US_ASCII);
            root.write(nb, 0, nb.length);
            for (int k = nb.length; k < ((nb.length + 4) & ~3); k++) root.write(0);
            off += (data[i].length + 3) & ~3;
        }
        while (root.size() < ((headers + 3) & ~3)) root.write(0);
        for (byte[] d : data) { root.write(d, 0, d.length); while ((root.size() & 3) != 0) root.write(0); }
        byte[] newMd = root.toByteArray();
        int[] where = new int[1];
        byte[] out = appendToLastSection(newMd, where);
        if (out == null) return null;
        put32(out, cli + 8, where[0]);
        put32(out, cli + 12, newMd.length);
        return out;
    }

    private static void putIdx(byte[] a, int o, int width, int v) {
        a[o] = (byte) v; a[o + 1] = (byte) (v >> 8);
        if (width == 4) { a[o + 2] = (byte) (v >> 16); a[o + 3] = (byte) (v >> 24); }
    }

    /** Where {@link #appendToLastSection} will put the next data (its RVA). */
    private int nextAppendRva() {
        int last = -1;
        for (int i = 0; i < sections; i++) {
            int sh = sectionTable + i * 40;
            if (last < 0 || u32(sh + 20) > u32(last + 20)) last = sh;
        }
        return u32(last + 12) + ((Math.max(u32(last + 8), 0) + 15) & ~15);
    }

    /** {@code data} at the end of the last section (16-aligned); its RVA in where[0]. Null if the
     *  file is not laid out for it (the last section not last in memory, or data after it). */
    private byte[] appendToLastSection(byte[] data, int[] where) {
        int last = -1;
        for (int i = 0; i < sections; i++) {
            int sh = sectionTable + i * 40;
            if (last < 0 || u32(sh + 20) > u32(last + 20)) last = sh;
        }
        for (int i = 0; i < sections; i++)
            if (u32(sectionTable + i * 40 + 12) > u32(last + 12)) return null;   // not last in memory too
        int va = u32(last + 12), vsize = u32(last + 8), raw = u32(last + 20), rawSize = u32(last + 16);
        if (raw + rawSize != b.length) return null;                             // data after it (a signature)
        int fileAlign = u32(opt + 36), sectAlign = u32(opt + 32);
        int at = (Math.max(vsize, 0) + 15) & ~15;
        int newVsize = at + data.length;
        int newRawSize = (newVsize + fileAlign - 1) / fileAlign * fileAlign;
        byte[] out = Arrays.copyOf(b, raw + newRawSize);
        System.arraycopy(data, 0, out, raw + at, data.length);
        put32(out, last + 8, newVsize);
        put32(out, last + 16, newRawSize);
        int ch = u32(last + 36);
        put32(out, last + 36, (ch | 0x40000040) & ~0x02000000);                 // read, initialized data, kept
        int image = (va + newVsize + sectAlign - 1) / sectAlign * sectAlign;
        if (image > u32(opt + 56)) put32(out, opt + 56, image);
        where[0] = va + at;
        return out;
    }

    /**
     * {@link #grant} for assemblies embedded as resources, as Brrainz's CrossPromotion keeps its real
     * code (Brrainz.CrossPromotionSteam[Deck].dll) and loads it with Assembly.Load(bytes): the outer DLL
     * had the grant, the inner one never did, and its prefix on the game's mod list failed on every
     * frame (FieldAccessException on WorkshopItemHook.steamAuthor; Camera+, Achtung and the other
     * Brrainz mods lost the right-hand panel of the in-game mod list, 2026-10-18). The resources are
     * written anew, the PE ones granted, at the end of the last section; the CLI header and the
     * ManifestResource offsets point there. Null when nothing changes.
     */
    static byte[] grantEmbedded(byte[] image) {
        try {
            return new AccessChecks(image).embedded();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private byte[] embedded() {
        parse();
        int count = rows[0x28];
        int resRva = u32(cli + 24);
        if (count == 0 || resRva == 0) return null;
        int res = offset(resRva);
        int implCol = 8 + si, implWidth = width(IMPLEMENTATION, 2, rows);
        java.util.List<int[]> list = new java.util.ArrayList<>();   // {row offset in file, data offset}
        for (int r = 0; r < count; r++) {
            int o = start[0x28] + r * size[0x28];
            if (idx(o + implCol, implWidth) != 0) continue;            // in another file
            list.add(new int[] { o, u32(o) });
        }
        list.sort((x, y) -> Integer.compare(x[1], y[1]));
        ByteArrayOutputStream blob = new ByteArrayOutputStream();
        int[] newOff = new int[list.size()];
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            int at = res + list.get(i)[1], len = u32(at);
            byte[] data = Arrays.copyOfRange(b, at + 4, at + 4 + len);
            if (len > 2 && data[0] == 'M' && data[1] == 'Z') {
                byte[] g = grant(data);
                if (g != null) { data = g; changed = true; }
            }
            newOff[i] = blob.size();
            le(blob, data.length, 4);
            blob.write(data, 0, data.length);
            while ((blob.size() & 7) != 0) blob.write(0);
        }
        if (!changed) return null;
        byte[] bytes = blob.toByteArray();
        int[] where = new int[1];
        byte[] out = appendToLastSection(bytes, where);
        if (out == null) return null;
        put32(out, cli + 24, where[0]);
        put32(out, cli + 28, bytes.length);
        for (int i = 0; i < list.size(); i++) put32(out, list.get(i)[0], newOff[i]);
        return out;
    }

    private void parse() {
        if (u16(0) != 0x5a4d) throw new IllegalStateException("not a PE file");
        int pe = u32(0x3c);
        if (u32(pe) != 0x4550) throw new IllegalStateException("not a PE file");
        sections = u16(pe + 6);
        opt = pe + 24;
        int magic = u16(opt);
        int dirs = opt + (magic == 0x20b ? 112 : magic == 0x10b ? 96 : -1);
        if (dirs < opt) throw new IllegalStateException("optional header");
        sectionTable = opt + u16(pe + 20);
        int cliRva = u32(dirs + 14 * 8);
        if (cliRva == 0) throw new IllegalStateException("not .NET");
        cli = offset(cliRva);
        md = offset(u32(cli + 8));
        if (u32(md) != 0x424a5342) throw new IllegalStateException("no metadata");
        int vlen = u32(md + 12);
        int p = md + 16 + vlen + 2;
        int n = u16(p); p += 2;
        for (int i = 0; i < n; i++) {
            int off = u32(p), size = u32(p + 4), q = p + 8, e = q;
            while (b[e] != 0) e++;
            String name = new String(b, q, e - q, StandardCharsets.US_ASCII);
            p = q + ((e - q + 4) & ~3);
            streamNames.add(name);
            streams.add(new int[] { md + off, size });
            if (name.equals("#~")) tables = md + off;
            else if (name.equals("#Strings")) { strings = md + off; stringsSize = size; }
            else if (name.equals("#Blob")) { blob = md + off; blobSize = size; }
            else if (name.equals("#-")) throw new IllegalStateException("uncompressed tables");
        }
        if (tables == 0 || strings == 0 || blob == 0) throw new IllegalStateException("streams");
        heapSizes = b[tables + 6] & 0xff;
        if ((heapSizes & 0x40) != 0) throw new IllegalStateException("extra data");
        long valid = u32(tables + 8) & 0xffffffffL | (long) u32(tables + 12) << 32;
        p = tables + 24;
        for (int i = 0; i < 64; i++) if ((valid >> i & 1) != 0) { rows[i] = u32(p); p += 4; }
        tableData = p;
        si = (heapSizes & 1) != 0 ? 4 : 2;
        bi = (heapSizes & 4) != 0 ? 4 : 2;
        size = rowSizes(rows, si, (heapSizes & 2) != 0 ? 4 : 2, bi);
        for (int t = 0, q = tableData; t < 64; t++) { start[t] = q; if (rows[t] > 0) q += rows[t] * size[t]; }
    }

    private String assemblyRefName(int row) {
        return string(idx(start[0x23] + (row - 1) * size[0x23] + 12 + bi, si));
    }

    /**
     * A file granted by the first build (TypeRef to the framework): the CLI header back on the
     * original metadata, which that build left in place ahead of its copy (the first "BSJB" in the
     * file that has no such TypeRef), then the grant again.
     */
    /** The #Blob heap holds this attribute argument (a SerString: length byte, UTF-8). */
    private boolean hasBlobString(String text) {
        byte[] t = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        outer:
        for (int i = blob; i + 1 + t.length <= blob + blobSize; i++) {
            if ((b[i] & 0xff) != t.length) continue;
            for (int j = 0; j < t.length; j++) if (b[i + 1 + j] != t[j]) continue outer;
            return true;
        }
        return false;
    }

    private byte[] regrant() {
        for (int at = 0; at + 4 <= b.length; at++) {
            if (at == md || b[at] != 'B' || b[at + 1] != 'S' || b[at + 2] != 'J' || b[at + 3] != 'B') continue;
            int rva = rvaOf(at);
            if (rva < 0) continue;
            byte[] c = b.clone();
            byte[] granted;
            try {
                put32(c, cli + 8, rva);
                put32(c, cli + 12, metadataLength(at));
                granted = new AccessChecks(c).run();
            } catch (RuntimeException e) {
                continue;   // not metadata after all
            }
            return granted != null ? granted : c;
        }
        return null;
    }

    private int metadataLength(int root) {
        int vlen = u32(root + 12), p = root + 16 + vlen + 2, n = u16(p), end = 0;
        p += 2;
        for (int i = 0; i < n; i++) {
            end = Math.max(end, u32(p) + u32(p + 4));
            int e = p + 8;
            while (b[e] != 0) e++;
            p = p + 8 + ((e - (p + 8) + 4) & ~3);
        }
        return end;
    }

    private int rvaOf(int fileOffset) {
        for (int i = 0; i < sections; i++) {
            int sh = sectionTable + i * 40;
            int raw = u32(sh + 20), rs = u32(sh + 16);
            if (fileOffset >= raw && fileOffset < raw + rs) return fileOffset - raw + u32(sh + 12);
        }
        return -1;
    }

    /** Row sizes of every table for these row counts and heap index widths (ECMA-335 II.22). */
    private static int[] rowSizes(int[] r, int si, int gi, int bi) {
        int tdor = width(TYPE_DEF_OR_REF, 2, r), hc = width(HAS_CONSTANT, 2, r);
        int hca = width(HAS_CUSTOM_ATTRIBUTE, 5, r), hfm = width(HAS_FIELD_MARSHAL, 1, r);
        int hds = width(HAS_DECL_SECURITY, 2, r), mrp = width(MEMBER_REF_PARENT, 3, r);
        int hs = width(HAS_SEMANTICS, 1, r), mdor = width(METHOD_DEF_OR_REF, 1, r);
        int mf = width(MEMBER_FORWARDED, 1, r), impl = width(IMPLEMENTATION, 2, r);
        int cat = width(CUSTOM_ATTRIBUTE_TYPE, 3, r), rs = width(RESOLUTION_SCOPE, 2, r);
        int tomd = width(TYPE_OR_METHOD_DEF, 1, r);
        int[] s = new int[64];
        s[0x00] = 2 + si + gi * 3;
        s[0x01] = rs + si * 2;
        s[0x02] = 4 + si * 2 + tdor + simple(0x04, r) + simple(0x06, r);
        s[0x03] = simple(0x04, r);
        s[0x04] = 2 + si + bi;
        s[0x05] = simple(0x06, r);
        s[0x06] = 4 + 2 + 2 + si + bi + simple(0x08, r);
        s[0x07] = simple(0x08, r);
        s[0x08] = 2 + 2 + si;
        s[0x09] = simple(0x02, r) + tdor;
        s[0x0a] = mrp + si + bi;
        s[0x0b] = 2 + hc + bi;
        s[0x0c] = hca + cat + bi;
        s[0x0d] = hfm + bi;
        s[0x0e] = 2 + hds + bi;
        s[0x0f] = 2 + 4 + simple(0x02, r);
        s[0x10] = 4 + simple(0x04, r);
        s[0x11] = bi;
        s[0x12] = simple(0x02, r) + simple(0x14, r);
        s[0x13] = simple(0x14, r);
        s[0x14] = 2 + si + tdor;
        s[0x15] = simple(0x02, r) + simple(0x17, r);
        s[0x16] = simple(0x17, r);
        s[0x17] = 2 + si + bi;
        s[0x18] = 2 + simple(0x06, r) + hs;
        s[0x19] = simple(0x02, r) + mdor * 2;
        s[0x1a] = si;
        s[0x1b] = bi;
        s[0x1c] = 2 + mf + si + simple(0x1a, r);
        s[0x1d] = 4 + simple(0x04, r);
        s[0x1e] = 8;
        s[0x1f] = 4;
        s[0x20] = 4 + 8 + 4 + bi + si * 2;
        s[0x21] = 4;
        s[0x22] = 12;
        s[0x23] = 8 + 4 + bi + si * 2 + bi;
        s[0x24] = 4 + simple(0x23, r);
        s[0x25] = 12 + simple(0x23, r);
        s[0x26] = 4 + si + bi;
        s[0x27] = 8 + si * 2 + impl;
        s[0x28] = 8 + si + impl;
        s[0x29] = simple(0x02, r) * 2;
        s[0x2a] = 2 + 2 + tomd + si;
        s[0x2b] = mdor + bi;
        s[0x2c] = simple(0x2a, r) + tdor;
        for (int i = 0x2d; i < 64; i++) if (r[i] > 0) throw new IllegalStateException("table " + i);
        return s;
    }

    private static int width(int[] tables, int bits, int[] r) {
        int max = 0;
        for (int t : tables) max = Math.max(max, r[t]);
        return max >= (1 << (16 - bits)) ? 4 : 2;
    }

    private static int simple(int t, int[] r) { return r[t] >= 65536 ? 4 : 2; }

    private int findString(String text) {
        byte[] want = (text + "\0").getBytes(StandardCharsets.UTF_8);
        outer:
        for (int i = 1; i + want.length <= stringsSize; i++) {
            if (b[strings + i - 1] != 0) continue;   // a whole entry, not the tail of another
            for (int j = 0; j < want.length; j++) if (b[strings + i + j] != want[j]) continue outer;
            return i;
        }
        return -1;
    }

    private static int append(ByteArrayOutputStream s, String text) {
        int at = s.size();
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        s.write(bytes, 0, bytes.length);
        s.write(0);
        return at;
    }

    private static int appendBlob(ByteArrayOutputStream s, byte[] data) {
        int at = s.size();
        compressed(s, data.length);
        s.write(data, 0, data.length);
        return at;
    }

    private static void compressed(ByteArrayOutputStream s, int n) {
        if (n < 0x80) s.write(n);
        else if (n < 0x4000) { s.write(0x80 | n >> 8); s.write(n & 0xff); }
        else throw new IllegalStateException("blob too long");
    }

    private static void pad(ByteArrayOutputStream s) { while ((s.size() & 3) != 0) s.write(0); }

    private static void le(ByteArrayOutputStream s, int v, int width) {
        s.write(v); s.write(v >> 8);
        if (width == 4) { s.write(v >> 16); s.write(v >> 24); }
    }

    private int offset(int rva) {
        for (int i = 0; i < sections; i++) {
            int sh = sectionTable + i * 40;
            int vs = u32(sh + 8), va = u32(sh + 12), rs = u32(sh + 16), raw = u32(sh + 20);
            if (rva >= va && rva < va + Math.max(vs, rs)) return rva - va + raw;
        }
        throw new IllegalStateException("rva " + rva);
    }

    private String string(int off) {
        int s = strings + off, e = s;
        while (b[e] != 0) e++;
        return new String(b, s, e - s, StandardCharsets.UTF_8);
    }

    private int idx(int o, int width) { return width == 4 ? u32(o) : u16(o); }
    private int u16(int o) { return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8; }
    private int u32(int o) { return u16(o) | u16(o + 2) << 16; }
    private static void put32(byte[] a, int o, int v) {
        a[o] = (byte) v; a[o + 1] = (byte) (v >> 8); a[o + 2] = (byte) (v >> 16); a[o + 3] = (byte) (v >> 24);
    }
}
