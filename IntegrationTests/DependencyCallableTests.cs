using System.Reflection;
using System.Runtime.CompilerServices;
using TestLibrary;
using TestLibrary.Dev.Other.Bycallable;
using TestLibrary.Gadgetry;

namespace IntegrationTests;

/// <summary>
/// Issue <a href="https://github.com/xxfast/kotlin-native-nuget/issues/637">#637</a> / ADR-247:
/// top-level extension functions declared in a dependency module (<c>:test-models</c>,
/// <c>dev.other.bycallable</c>) bind once <c>admitCallable(...)</c> names them, exactly as the same
/// declarations would bind if they lived in <c>:test-library</c>. <see cref="Gadget"/> and
/// <see cref="GadgetState"/> are already declared through <see cref="GadgetBench"/>, so a red run
/// here means the callables are missing, not the types.
/// <para>
/// Oreo's laser pointer sits idle; Mylo pounces on it.
/// </para>
/// </summary>
public class DependencyCallableTests
{
    private const int MyloGadget = 7;

    [Fact]
    public async Task State_FlowOfSealedExtension_EmitsIdleThenActive()
    {
        using Gadget gadget = GadgetBench.MakeGadget(MyloGadget);
        var states = new List<GadgetState>();

        using (KotlinFlow<GadgetState> flow = gadget.State())
        {
            await foreach (GadgetState state in flow) states.Add(state);
        }

        Assert.Equal(2, states.Count);
        Assert.IsType<GadgetState.Idle>(states[0]);
        var active = Assert.IsType<GadgetState.Active>(states[1]);
        Assert.Equal(MyloGadget, active.Id);
        Assert.Equal("Mylo pounces on gadget 7", GadgetBench.DescribeState(active));

        foreach (GadgetState state in states) state.Dispose();
    }

    [Fact]
    public void StateCount_SyncExtension_ReturnsTheNumberOfStates()
    {
        using Gadget gadget = GadgetBench.MakeGadget(MyloGadget);

        Assert.Equal(2, gadget.StateCount());
    }

    [Fact]
    public void Extensions_LiveOnTheModuleLocalOwner_InTheDeclaringPackageNamespace()
    {
        // ADR-247: no naming rule of its own. The owner is what ADR-238 emits for a module-local
        // extension on the same receiver, in the declaring package's namespace.
        Type owner = typeof(GadgetExtensions);
        Assert.Equal("TestLibrary.Dev.Other.Bycallable", owner.Namespace);
        Assert.True(owner.IsAbstract && owner.IsSealed, "the owner is a static class");

        foreach (string name in new[] { "State", "StateCount" })
        {
            MethodInfo method = owner.GetMethod(name, BindingFlags.Public | BindingFlags.Static)!;
            Assert.NotNull(method);
            Assert.True(method.IsDefined(typeof(ExtensionAttribute)), $"{name} is a C# extension");
            Assert.Equal(typeof(Gadget), method.GetParameters().Single().ParameterType);
        }

        Assert.Equal(typeof(KotlinFlow<GadgetState>), owner.GetMethod("State")!.ReturnType);
        Assert.Equal(typeof(int), owner.GetMethod("StateCount")!.ReturnType);
    }
}
