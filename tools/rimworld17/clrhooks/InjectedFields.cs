// Injected fields of RimWorld 1.7 ([Waylith.Injection.InjectedField]) on stock .NET.
//
// A mod declares an empty accessor, e.g. VEF's
//     [InjectedField(Initializer = "Create")]
//     public static extern ref CachedPawnData ScalingDataField(this Pawn pawn);
// and the game's own runtime adds a real field to Pawn and gives the accessor a body that reads it.
// Stock .NET can neither add a field to a loaded type nor replace a method body, so the accessor
// stayed empty and every call threw BadImageFormatException (VEF 2026-12: hundreds of errors per
// frame, and a crash while loading a save).
//
// Instead, before the game starts, RimDroid's patcher (app: game/AccessChecks.injectFields) gives
// each such accessor a body that calls one of the methods below. The value lives beside the object,
// in a ConditionalWeakTable keyed by the object (it goes away with it), one table per accessor:
// the accessor's own function pointer is the key. The first read creates it with the initializer,
// as the game's injected field would have been initialized (with the target, or with nothing), or
// leaves default(T).
using System;
using System.Collections.Concurrent;
using System.Runtime.CompilerServices;

namespace RimDroid
{
    public static unsafe class InjectedFields
    {
        private sealed class Box<T>
        {
            public T Value;
        }

        private static class Store<TOwner, T> where TOwner : class
        {
            internal static readonly ConcurrentDictionary<IntPtr, ConditionalWeakTable<TOwner, Box<T>>> Tables =
                new ConcurrentDictionary<IntPtr, ConditionalWeakTable<TOwner, Box<T>>>();
        }

        private static Box<T> BoxOf<TOwner, T>(TOwner owner, IntPtr key, IntPtr init, int initArity) where TOwner : class
        {
            ConditionalWeakTable<TOwner, Box<T>> table =
                Store<TOwner, T>.Tables.GetOrAdd(key, _ => new ConditionalWeakTable<TOwner, Box<T>>());
            if (table.TryGetValue(owner, out Box<T> box)) return box;
            box = new Box<T>();
            if (init != IntPtr.Zero)
                box.Value = initArity == 1 ? ((delegate*<TOwner, T>)init)(owner) : ((delegate*<T>)init)();
            // Another thread may have added one meanwhile: everyone gets the same box.
            return table.GetValue(owner, _ => box);
        }

        /// <summary>A ref getter: <c>static ref T F(TOwner owner)</c>.</summary>
        public static ref T Ref<TOwner, T>(TOwner owner, IntPtr key, IntPtr init, int initArity) where TOwner : class
        {
            return ref BoxOf<TOwner, T>(owner, key, init, initArity).Value;
        }

        /// <summary>A getter: <c>static T F(TOwner owner)</c>.</summary>
        public static T Get<TOwner, T>(TOwner owner, IntPtr key, IntPtr init, int initArity) where TOwner : class
        {
            return BoxOf<TOwner, T>(owner, key, init, initArity).Value;
        }

        /// <summary>A setter: <c>static void F(TOwner owner, T value)</c>.</summary>
        public static void Set<TOwner, T>(TOwner owner, T value, IntPtr key, IntPtr init, int initArity) where TOwner : class
        {
            BoxOf<TOwner, T>(owner, key, init, initArity).Value = value;
        }

        // ---- Prepatcher's [DefaultValue(constant)]: the value starts as that constant ----

        private static Box<T> BoxWithDefault<TOwner, T>(TOwner owner, IntPtr key, T dflt) where TOwner : class
        {
            ConditionalWeakTable<TOwner, Box<T>> table =
                Store<TOwner, T>.Tables.GetOrAdd(key, _ => new ConditionalWeakTable<TOwner, Box<T>>());
            if (table.TryGetValue(owner, out Box<T> box)) return box;
            box = new Box<T> { Value = dflt };
            return table.GetValue(owner, _ => box);
        }

        public static ref T RefD<TOwner, T>(TOwner owner, IntPtr key, T dflt) where TOwner : class
        {
            return ref BoxWithDefault(owner, key, dflt).Value;
        }

        public static T GetD<TOwner, T>(TOwner owner, IntPtr key, T dflt) where TOwner : class
        {
            return BoxWithDefault(owner, key, dflt).Value;
        }

        public static void SetD<TOwner, T>(TOwner owner, T value, IntPtr key, T dflt) where TOwner : class
        {
            BoxWithDefault(owner, key, dflt).Value = value;
        }

        // ---- Prepatcher's [InjectComponent]: the first component of type T in the owner's list ----
        // The game fills such a field right after the owner's components are made (ThingWithComps.comps,
        // Map / World / Game.components). Here it is looked up on access, again while none is found
        // (a read before the components exist must not stay null for good).

        private static readonly ConcurrentDictionary<Type, System.Reflection.FieldInfo> componentLists =
            new ConcurrentDictionary<Type, System.Reflection.FieldInfo>();

        private static System.Collections.IEnumerable ComponentsOf(object owner)
        {
            System.Reflection.FieldInfo list = componentLists.GetOrAdd(owner.GetType(), t =>
            {
                const System.Reflection.BindingFlags flags = System.Reflection.BindingFlags.Instance
                        | System.Reflection.BindingFlags.Public | System.Reflection.BindingFlags.NonPublic;
                for (Type c = t; c != null; c = c.BaseType)
                {
                    System.Reflection.FieldInfo f = c.GetField("comps", flags) ?? c.GetField("components", flags);
                    if (f != null && typeof(System.Collections.IEnumerable).IsAssignableFrom(f.FieldType)) return f;
                }
                return null;
            });
            return list?.GetValue(owner) as System.Collections.IEnumerable;
        }

        public static ref T RefC<TOwner, T>(TOwner owner, IntPtr key) where TOwner : class
        {
            Box<T> box = BoxWithDefault<TOwner, T>(owner, key, default);
            if (box.Value == null)
            {
                System.Collections.IEnumerable comps = ComponentsOf(owner);
                if (comps != null)
                    foreach (object c in comps)
                        if (c is T found) { box.Value = found; break; }
            }
            return ref box.Value;
        }

        public static T GetC<TOwner, T>(TOwner owner, IntPtr key) where TOwner : class
        {
            return RefC<TOwner, T>(owner, key);
        }
    }
}
