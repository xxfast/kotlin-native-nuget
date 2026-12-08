# A value-class secondary constructor with a `List` parameter is missing `using System.Collections.Generic`

Found while binding a bound interface on value-class members (ADR-245 slice 2). Not checked against `main`, so it may predate the slice.

```kotlin
@JvmInline
value class Tag(val name: String) {
  constructor(names: List<String>, sep: Char) : this(names.joinToString(sep.toString()))
}
```

The generated C# spells the parameter `IReadOnlyList<string>` but the file has no `using System.Collections.Generic;`, so `nugetCompileInterop` fails with CS0246. Cause not investigated: the using is presumably added from the other routes' collection use, not from a value-class constructor. Fix shape: add a fixture with exactly this declaration, then make the value-class constructor route request the using.
