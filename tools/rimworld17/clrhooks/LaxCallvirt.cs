// WaylithClr.LaxCallvirt for code that mods hand to Harmony (2026-12-12).
//
// Mods written for the Mono era emit `callvirt` to STATIC methods from their transpilers, e.g.
// Combat Extended: new CodeInstruction(OpCodes.Callvirt, AccessTools.Method(typeof(...),
// "GetRandWindShift")) in Fire.TrySpread, the same for IsHeadwear (ApparelGraphicRecordGetter
// .TryGetGraphicApparel) and RenderSpecial (PawnGraphicSet). Mono accepted it, the game's own runtime
// has a switch for it, stock .NET refuses to compile the patched method ("MissingMethodException:
// Method not found: '?'"), and CE stops applying the rest of its patches at the first one.
//
// A callvirt to a static method can only mean a plain call, so when 0Harmony loads:
//  - CodeInstruction's constructor gets a prefix that turns such a callvirt into call;
//  - CodeTranspiler.GetResult (the instructions after every transpiler ran) gets a postfix doing the
//    same, for transpilers that change an instruction's opcode after creating it.
// Calls to instance methods are left alone.
using System;
using System.Collections;
using System.Reflection;
using System.Reflection.Emit;

public static class RimDroidLaxCallvirt
{
    static bool patched;
    static int fixedCount;
    static Action<int, string> log;
    static FieldInfo opcodeField, operandField;

    internal static void Install(Assembly harmony, Action<int, string> logger)
    {
        if (patched) return;
        log = logger;
        try
        {
            Type harmonyType = harmony.GetType("HarmonyLib.Harmony");
            Type harmonyMethod = harmony.GetType("HarmonyLib.HarmonyMethod");
            Type codeInstruction = harmony.GetType("HarmonyLib.CodeInstruction");
            if (harmonyType == null || harmonyMethod == null || codeInstruction == null)
            {
                log(5, "lax callvirt: Harmony types not found");
                return;
            }
            opcodeField = codeInstruction.GetField("opcode");
            operandField = codeInstruction.GetField("operand");
            MethodInfo patch = null;
            foreach (MethodInfo m in harmonyType.GetMethods(BindingFlags.Public | BindingFlags.Instance))
            {
                ParameterInfo[] p = m.GetParameters();
                if (m.Name == "Patch" && p.Length >= 3 && p[0].ParameterType == typeof(MethodBase)) { patch = m; break; }
            }
            if (patch == null) { log(5, "lax callvirt: Harmony.Patch not found"); return; }
            object instance = Activator.CreateInstance(harmonyType, "rimdroid.laxcallvirt");

            int done = 0;
            // new CodeInstruction(OpCode opcode, object operand = null)
            ConstructorInfo ctor = codeInstruction.GetConstructor(new[] { typeof(OpCode), typeof(object) });
            if (ctor != null)
            {
                object prefix = Activator.CreateInstance(harmonyMethod, typeof(RimDroidLaxCallvirt).GetMethod(nameof(CtorPrefix)));
                object[] args = new object[patch.GetParameters().Length];
                args[0] = ctor;
                args[1] = prefix;   // (original, prefix, postfix, ...)
                patch.Invoke(instance, args);
                done++;
            }
            // CodeTranspiler.GetResult: internal, its signature differs between Harmony versions.
            Type transpiler = harmony.GetType("HarmonyLib.CodeTranspiler");
            MethodInfo getResult = null;
            if (transpiler != null)
                foreach (MethodInfo m in transpiler.GetMethods(BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.Static | BindingFlags.DeclaredOnly))
                    if (m.Name == "GetResult" && typeof(IEnumerable).IsAssignableFrom(m.ReturnType)) { getResult = m; break; }
            if (getResult != null && opcodeField != null && operandField != null)
            {
                object postfix = Activator.CreateInstance(harmonyMethod, typeof(RimDroidLaxCallvirt).GetMethod(nameof(ResultPostfix)));
                object[] args = new object[patch.GetParameters().Length];
                args[0] = getResult;
                args[2] = postfix;
                patch.Invoke(instance, args);
                done++;
            }
            patched = true;
            log(4, "lax callvirt: " + (ctor != null ? "CodeInstruction constructor" : "no constructor")
                   + (getResult != null ? " and CodeTranspiler.GetResult" : ", no GetResult") + " patched (Harmony "
                   + harmony.GetName().Version + ")");
        }
        catch (Exception e)
        {
            log(5, "lax callvirt: cannot patch: " + (e.InnerException ?? e).Message);
        }
    }

    static bool IsStaticCallvirt(OpCode op, object operand)
    {
        return op == OpCodes.Callvirt && operand is MethodInfo m && m.IsStatic;
    }

    static void Report(object operand)
    {
        fixedCount++;
        if (fixedCount <= 20)
        {
            MethodInfo m = (MethodInfo)operand;
            log?.Invoke(4, "lax callvirt: callvirt to static " + m.DeclaringType?.FullName + "." + m.Name + " made a call");
        }
    }

    // Prefix on CodeInstruction(OpCode opcode, object operand): arguments by position.
    public static void CtorPrefix(ref OpCode __0, object __1)
    {
        if (!IsStaticCallvirt(__0, __1)) return;
        __0 = OpCodes.Call;
        Report(__1);
    }

    // Postfix on CodeTranspiler.GetResult: the final instruction list.
    public static void ResultPostfix(object __result)
    {
        if (!(__result is IEnumerable list)) return;
        try
        {
            foreach (object ci in list)
            {
                if (ci == null || ci.GetType() != opcodeField.DeclaringType) continue;
                object operand = operandField.GetValue(ci);
                if (!IsStaticCallvirt((OpCode)opcodeField.GetValue(ci), operand)) continue;
                opcodeField.SetValue(ci, OpCodes.Call);
                Report(operand);
            }
        }
        catch (Exception e)
        {
            log?.Invoke(5, "lax callvirt: " + e.Message);
        }
    }
}
