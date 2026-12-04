// Mono-only runtime members that RimWorld 1.7's own runtime (WaylithClr) still offers to old mods,
// and stock .NET does not: a mod built against Mono's corlib (Adaptive Storage Framework's 1.6
// assembly, loaded on 1.7) calls Array.UnsafeLoad / UnsafeStore and JitHelpers.UnsafeEnumCast, and
// on stock .NET every such call threw MissingMethodException or TypeLoadException. Its prefix on
// the map's thing drawing and on DropPodIncoming failed, so the colonists' drop pods never landed
// and a new colony had no pawns (2026-12-02).
//
// RimDroid's patcher (app: game/AccessChecks.monoCompat) points a mod's TypeRef to
// System.Runtime.CompilerServices.JitHelpers at this assembly, and moves its MemberRefs to
// System.Array.UnsafeLoad / UnsafeStore onto that same type. The bodies are the game's runtime's.
//
// The same mod publicizes Mono corlib's internal System.Runtime.CompilerServices.Unsafe, so its
// TypeRef names mscorlib, and the .NET mscorlib facade does not forward that type: storing an item
// threw TypeLoadException and the items in its storage went invisible (2026-12-04). The patcher
// points that TypeRef here too, and this forwarder sends it on to System.Runtime (Add, As, AsRef,
// AddByteOffset, CopyBlock, InitBlockUnaligned have the same signatures as Mono's).
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;

[assembly: TypeForwardedTo(typeof(Unsafe))]

namespace System.Runtime.CompilerServices
{
    public static class JitHelpers
    {
        private static class EnumInfo<T> where T : struct
        {
            public static readonly TypeCode Code =
                Type.GetTypeCode(typeof(T).IsEnum ? Enum.GetUnderlyingType(typeof(T)) : typeof(T));
        }

        public static int UnsafeEnumCast<T>(T val) where T : struct
        {
            switch (EnumInfo<T>.Code)
            {
                case TypeCode.SByte: return Unsafe.As<T, sbyte>(ref val);
                case TypeCode.Byte: return Unsafe.As<T, byte>(ref val);
                case TypeCode.Int16: return Unsafe.As<T, short>(ref val);
                case TypeCode.UInt16: return Unsafe.As<T, ushort>(ref val);
                case TypeCode.Int64:
                case TypeCode.UInt64: return (int)Unsafe.As<T, long>(ref val);
                default: return Unsafe.As<T, int>(ref val);
            }
        }

        public static long UnsafeEnumCastLong<T>(T val) where T : struct
        {
            switch (EnumInfo<T>.Code)
            {
                case TypeCode.SByte: return Unsafe.As<T, sbyte>(ref val);
                case TypeCode.Byte: return Unsafe.As<T, byte>(ref val);
                case TypeCode.Int16: return Unsafe.As<T, short>(ref val);
                case TypeCode.UInt16: return Unsafe.As<T, ushort>(ref val);
                case TypeCode.Int32: return Unsafe.As<T, int>(ref val);
                case TypeCode.UInt32: return Unsafe.As<T, uint>(ref val);
                default: return Unsafe.As<T, long>(ref val);
            }
        }

        /// <summary>System.Array.UnsafeLoad (Mono): an element without the bounds check.</summary>
        public static T UnsafeLoad<T>(T[] array, int index)
        {
            return Unsafe.Add(ref MemoryMarshal.GetArrayDataReference(array), index);
        }

        /// <summary>System.Array.UnsafeStore (Mono).</summary>
        public static void UnsafeStore<T>(T[] array, int index, T value)
        {
            Unsafe.Add(ref MemoryMarshal.GetArrayDataReference(array), index) = value;
        }
    }
}
