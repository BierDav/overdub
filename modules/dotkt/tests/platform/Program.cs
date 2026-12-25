using Overdub.Clr;
using System.Runtime.CompilerServices;

static void Check(bool ok, string message)
{
    if (!ok) throw new InvalidOperationException(message);
}

// The same register program must wrap at 32 bits for Int and 64 bits for Long.
var supported = RuntimeFeature.IsDynamicCodeSupported && RuntimeFeature.IsDynamicCodeCompiled;
var add = Jit.Compile([10, 2, 0, 1, 117, 2], 3);
Check((add != null) == supported, "JIT availability disagrees with the host");
if (supported)
{
    Check(add!.Run([int.MaxValue, 1, 0]) == int.MinValue, "Int addition overflow");
    var wide = Jit.Compile([23, 2, 0, 1, 117, 2], 3);
    Check(wide!.Run([long.MaxValue, 1, 0]) == long.MinValue, "Long addition overflow");
    var multiply = Jit.Compile([3, 1, 5, 12, 2, 0, 1, 117, 2, 122, 4, 0], 3);
    Check(multiply!.Run([int.MaxValue, 0, 0]) == unchecked(int.MaxValue * 5), "Int multiply");
    var increment = Jit.Compile([49, 1, 0, -1, 117, 1], 2);
    Check(increment!.Run([int.MinValue, 0]) == int.MaxValue, "Immediate addition");
}
Check(Jit.Compile([84, 1, 0, 117, 0], 1) == null, "Native calls stay interpreted");
Check(Jit.Compile([13, 0, 0, 1, 117, 0], 2) == null, "Division stays interpreted");
Check(Jit.Compile([10, 0, 1], 2) == null, "Truncated operation");
Check(Jit.Compile([117, -1], 1) == null, "Negative register");
Check(Jit.Compile([117, 1], 1) == null, "Register beyond frame");
Check(Jit.Compile([3, 0, 1], 1) == null, "Missing return");
var first = new object();
var second = new object();
var cached = Jit.ForFunction(first, [3, 0, 42, 117, 0], 1);
if (supported)
{
    Check(cached != null && cached.Run([0]) == 42, "Compiled function result");
    Check(ReferenceEquals(cached, Jit.ForFunction(first, [3, 0, 42, 117, 0], 1)), "Reuse compiled function");
    Check(Jit.ForFunction(second, [3, 0, 43, 117, 0], 1)!.Run([0]) == 43, "Separate update identities");
}
AppContext.SetSwitch("Overdub.DisableJit", true);
Check(Jit.ForFunction(first, [3, 0, 42, 117, 0], 1) == null, "Disable previously compiled function");
Check(Jit.Compile([117, 0], 1) == null, "Explicit interpreter mode");
Console.WriteLine($"Platform tests passed. Dynamic code supported and compiled = {supported}");
