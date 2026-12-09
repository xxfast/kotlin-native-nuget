# Residuals from the slice 4 review round

Found in the review fix round of the `kotlin-winrt` runtime-class crossing (ADR-245, #623 slice 4, #630).

- A multi-payload callback takes every COM pointer before it invokes, but a non-COM payload expression (a GCHandle `HandleOut`, a `retain`) still runs inline after them. If that expression throws, the box it already created is stranded. Fix shape: take those boxes into locals under the same `try`.
- A Kotlin class named `Func<A,B>` in the exported package breaks every other unqualified `Func` use in the generated C#. Pre-existing, found while qualifying `Func` in `NugetWinRT.Claim`; qualify the generated spellings with `global::System.Func`.
- One unexplained WinRT test host failure: 33 of 45 `WinRTIntegrationTests` failed with "There was an error during file or class initialization" on the first run after a mutated pack. Cause lead (slice 5): a Kotlin top-level initializer sometimes throws `ArrayIndexOutOfBoundsException`, after which every access fails with that message. Measured with `--no-build` loops on one pack each: 3 of 100 runs on slice 5, 8 of 100 without `PlaylistTests.ListThatFailsPartWay`, 7 of 100 on a fresh pack at `49eff341`. It predates slice 5. The cause is under investigation in the next slice.
