using System;
using System.Reflection;
using System.Runtime.CompilerServices;

namespace RimDroid
{
    // What the player is placing, for the overlay's one-finger building on the native engine (RimWorld
    // 1.6; the same query as RimWorld 1.7's RimDroidClrHooks.PollPlacing, 2026-12-03). Polled once a
    // frame on the main thread (Bridge.BeginFrame) and handed to il2mono (pad.c), where the overlay
    // reads it over JNI (NativeInput.placingMode). The value:
    //   0 nothing placed;
    //   1 a single building or item (Designator_Place, no drag), with bits 2-9 the map cell size in
    //     screen pixels and bits 10-20 / 21-31 the cell under the pointer: a finger slides its ghost,
    //     a tap on the ghost places it;
    //   2 a draggable designator (walls, conduits, floors, zones): a finger drags it with the left button.
    static class Placing
    {
        [MethodImpl(MethodImplOptions.InternalCall)]
        static extern void SetMode(int mode);

        static Assembly boundTo;
        static bool bound, failed;
        static MethodInfo mapGet, dmGet, selGet, selStyleGet, styleGet, dragGet, cellSize, mouseCell;
        static FieldInfo defName, styles, dropdownActive, lastUIScale, intX, intZ;
        static Type placeType, dropdownType;
        static object cachedDes;
        static int cachedMode, last = -1;

        internal static void Poll(Assembly game)
        {
            if (failed || game == null) return;
            if (!bound || boundTo != game) Bind(game);
            int mode = bound ? Query() : 0;
            if (mode == last) return;
            last = mode;
            try { SetMode(mode); }
            catch (Exception) { failed = true; }   // an older il2mono without the call: building stays off
        }

        static void Bind(Assembly a)
        {
            boundTo = a;
            bound = false;
            cachedDes = null;
            try
            {
                const BindingFlags any = BindingFlags.Public | BindingFlags.NonPublic;
                Type find = a.GetType("Verse.Find", false), dm = a.GetType("Verse.DesignatorManager", false);
                Type des = a.GetType("Verse.Designator", false), def = a.GetType("Verse.Def", false);
                Type cat = a.GetType("Verse.DrawStyleCategoryDef", false);
                placeType = a.GetType("RimWorld.Designator_Place", false);
                dropdownType = a.GetType("RimWorld.Designator_Dropdown", false);
                if (find == null || dm == null || des == null || placeType == null) return;
                mapGet = Getter(find, "CurrentMap", BindingFlags.Static | any);
                dmGet = Getter(find, "DesignatorManager", BindingFlags.Static | any);
                selGet = Getter(dm, "SelectedDesignator", BindingFlags.Instance | any);
                selStyleGet = Getter(dm, "SelectedStyle", BindingFlags.Instance | any);
                // RimWorld 1.6 has DrawStyleCategory ("Default" for single buildings, "Walls", "Floors",
                // "Zones"... for draggable ones); older builds had DraggableDimensions.
                styleGet = Getter(des, "DrawStyleCategory", BindingFlags.Instance | any);
                dragGet = Getter(des, "DraggableDimensions", BindingFlags.Instance | any)
                    ?? des.GetMethod("DraggableDimensions", BindingFlags.Instance | any, null, Type.EmptyTypes, null);
                if (mapGet == null || dmGet == null || selGet == null) return;
                defName = def != null ? def.GetField("defName", BindingFlags.Instance | any) : null;
                styles = cat != null ? cat.GetField("styles", BindingFlags.Instance | any) : null;
                dropdownActive = dropdownType != null ? dropdownType.GetField("activeDesignator", BindingFlags.Instance | any) : null;
                Type ui = a.GetType("Verse.UI", false), iv3 = a.GetType("Verse.IntVec3", false);
                if (ui != null)
                {
                    cellSize = ui.GetMethod("CurUICellSize", BindingFlags.Static | BindingFlags.Public, null, Type.EmptyTypes, null);
                    lastUIScale = ui.GetField("lastUIScale", BindingFlags.Static | any);
                    mouseCell = ui.GetMethod("MouseCell", BindingFlags.Static | BindingFlags.Public, null, Type.EmptyTypes, null);
                }
                if (iv3 != null)
                {
                    intX = iv3.GetField("x", BindingFlags.Instance | BindingFlags.Public);
                    intZ = iv3.GetField("z", BindingFlags.Instance | BindingFlags.Public);
                }
                bound = true;
                UnityEngine.Debug.Log("RIMDROID bridge: placement query bound (drawStyle=" + (styleGet != null) + ")");
            }
            catch (Exception e)
            {
                UnityEngine.Debug.LogWarning("RIMDROID bridge: placement query unavailable: " + e.GetBaseException().Message);
            }
        }

        static MethodInfo Getter(Type t, string name, BindingFlags flags)
        {
            PropertyInfo p = t.GetProperty(name, flags);
            return p != null ? p.GetGetMethod(true) : null;
        }

        static object Unwrap(object des)
        {
            try
            {
                if (dropdownType != null && dropdownActive != null && dropdownType.IsInstanceOfType(des))
                {
                    object inner = dropdownActive.GetValue(des);
                    if (inner != null) return inner;
                }
            }
            catch (Exception) { }
            return des;
        }

        static bool SingleCell(string name)
        {
            return string.IsNullOrEmpty(name)
                || string.Equals(name, "Default", StringComparison.OrdinalIgnoreCase)
                || string.Equals(name, "SingleCell", StringComparison.OrdinalIgnoreCase)
                || string.Equals(name, "Single", StringComparison.OrdinalIgnoreCase);
        }

        static string NameOf(object def)
        {
            if (def == null) return null;
            try
            {
                string n = defName != null ? defName.GetValue(def) as string : null;
                return n ?? def.ToString();
            }
            catch (Exception) { return null; }
        }

        static int Classify(object dm, object des)
        {
            try
            {
                object cat = styleGet != null ? styleGet.Invoke(des, null) : null;
                if (cat != null && !SingleCell(NameOf(cat)))
                {
                    bool onlySingle = false;
                    System.Collections.IList list = styles != null ? styles.GetValue(cat) as System.Collections.IList : null;
                    if (list != null && (list.Count == 0 || (list.Count == 1 && SingleCell(NameOf(list[0]))))) onlySingle = true;
                    if (!onlySingle)
                    {
                        object cur = selStyleGet != null && dm != null ? selStyleGet.Invoke(dm, null) : null;
                        if (cur != null && SingleCell(NameOf(cur))) return placeType.IsInstanceOfType(des) ? 1 : 0;
                        return 2;
                    }
                }
            }
            catch (Exception) { }
            try
            {
                if (dragGet != null && Convert.ToInt32(dragGet.Invoke(des, null)) > 0) return 2;
            }
            catch (Exception) { }
            return placeType.IsInstanceOfType(des) ? 1 : 0;
        }

        static int Query()
        {
            try
            {
                if (mapGet.Invoke(null, null) == null) return 0;
                object dm = dmGet.Invoke(null, null);
                if (dm == null) return 0;
                object des = selGet.Invoke(dm, null);
                if (des == null) { cachedDes = null; cachedMode = 0; return 0; }
                des = Unwrap(des);
                if (!ReferenceEquals(des, cachedDes)) { cachedDes = des; cachedMode = Classify(dm, des); }
                if (cachedMode != 1) return cachedMode;
                int cellPx = 32, cx = 0, cz = 0;
                try
                {
                    if (cellSize != null && cellSize.ReturnType == typeof(float))
                    {
                        float uiCell = (float)cellSize.Invoke(null, null);
                        float scale = lastUIScale != null ? Convert.ToSingle(lastUIScale.GetValue(null)) : 1f;
                        int px = (int)Math.Round(uiCell * (scale > 0f ? scale : 1f));
                        cellPx = px < 4 ? 4 : (px > 255 ? 255 : px);
                    }
                    if (mouseCell != null && intX != null && intZ != null)
                    {
                        object cell = mouseCell.Invoke(null, null);
                        if (cell != null)
                        {
                            cx = Convert.ToInt32(intX.GetValue(cell)) & 0x7FF;
                            cz = Convert.ToInt32(intZ.GetValue(cell)) & 0x7FF;
                        }
                    }
                }
                catch (Exception) { }
                return 1 | (cellPx << 2) | (cx << 10) | (cz << 21);
            }
            catch (Exception)
            {
                return 0;
            }
        }
    }
}
