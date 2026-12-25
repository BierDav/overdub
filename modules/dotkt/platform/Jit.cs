using System.Linq.Expressions;
using System.Runtime.CompilerServices;

namespace Overdub.Clr;

/// Compiles straight-line primitive operations from Overdub's Op.kt register format.
public sealed class Jit
{
    // Cache negative results too. Function identity separates successive updates.
    private static readonly ConditionalWeakTable<object, Lazy<Jit?>> Cache = new();

    public static Jit? ForFunction(object function, int[] code, int registers)
    {
        if (!RuntimeFeature.IsDynamicCodeSupported || !RuntimeFeature.IsDynamicCodeCompiled ||
            (AppContext.TryGetSwitch("Overdub.DisableJit", out var disabled) && disabled)) return null;
        if (!Cache.TryGetValue(function, out var entry))
            entry = GetOrAdd(function, code, registers);
        return entry.Value;
    }

    private static Lazy<Jit?> GetOrAdd(object function, int[] code, int registers) =>
        Cache.GetValue(function, _ => new Lazy<Jit?>(() => Compile(code, registers)));

    private readonly Func<long[], long> run;
    private Jit(Func<long[], long> run) => this.run = run;
    public long Run(long[] registers) => run(registers);

    private enum Op
    {
        MovP = 2, Ldi = 3, Add = 10, Sub = 11, Mul = 12,
        LAdd = 23, LSub = 24, LMul = 25, AddI = 49, Rtp = 117
    }

    public static Jit? Compile(int[] code, int registers)
    {
        if (!RuntimeFeature.IsDynamicCodeSupported || !RuntimeFeature.IsDynamicCodeCompiled ||
            (AppContext.TryGetSwitch("Overdub.DisableJit", out var disabled) && disabled) ||
            registers <= 0 || code.Length > 1024) return null;

        var frame = Expression.Parameter(typeof(long[]), "registers");
        var body = new List<Expression>();
        bool Valid(int index) => (uint)index < (uint)registers;
        Expression Slot(int index) => Expression.ArrayAccess(frame, Expression.Constant(index));
        int pc = 0;
        while (pc + 1 < code.Length)
        {
            var op = (Op)code[pc++];
            var dest = code[pc++];
            if (!Valid(dest)) return null;
            if (op == Op.Rtp)
            {
                // The compiler can append unreachable error instructions after the return.
                body.Add(Slot(dest));
                try
                {
                    return new Jit(Expression.Lambda<Func<long[], long>>(
                        Expression.Block(body), frame).Compile());
                }
                catch (NotSupportedException) { return null; }
                catch (System.Security.SecurityException) { return null; }
            }
            if (pc >= code.Length) return null;
            var a = code[pc++];
            Expression value;
            if (op == Op.Ldi) value = Expression.Constant((long)a);
            else if (!Valid(a)) return null;
            else if (op == Op.MovP) value = Slot(a);
            else
            {
                if (pc >= code.Length) return null;
                var b = code[pc++];
                if (op != Op.AddI && !Valid(b)) return null;
                var wide = op is Op.LAdd or Op.LSub or Op.LMul;
                Expression Operand(int index) => wide ? Slot(index) : Expression.Convert(Slot(index), typeof(int));
                var left = Operand(a);
                Expression right = op == Op.AddI ? Expression.Constant(b) : Operand(b);
                switch (op)
                {
                    case Op.Add or Op.LAdd or Op.AddI: value = Expression.Add(left, right); break;
                    case Op.Sub or Op.LSub: value = Expression.Subtract(left, right); break;
                    case Op.Mul or Op.LMul: value = Expression.Multiply(left, right); break;
                    default: return null;
                }
                if (!wide) value = Expression.Convert(value, typeof(long));
            }
            body.Add(Expression.Assign(Slot(dest), value));
        }
        return null;
    }
}
