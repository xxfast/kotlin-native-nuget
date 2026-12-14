package io.github.xxfast.kotlin.native.nuget.processor.forward

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ADR-245 decision 9: which `struct(...)` signatures cross as bytes C# reads as its own struct.
 * Each signature is the one the 10.0.19041.0 projection carries, or a malformed one.
 */
class KotlinWinRTStructSignatureTest {

  @Test
  fun `numbers, bools, enums and nested blittable structs are blittable`() {
    listOf(
      "struct(Windows.Graphics.SizeInt32;i4;i4)",
      "struct(Windows.Networking.Sockets.BandwidthStatistics;u8;u8;u8;u8;b1;b1)",
      "struct(Windows.Media.MediaTimeRange;struct(Windows.Foundation.TimeSpan;i8);" +
        "struct(Windows.Foundation.TimeSpan;i8))",
      "struct(Windows.Media.Core.TimedTextPoint;f8;f8;enum(Windows.Media.Core.TimedTextUnit;i4))",
      "struct(Windows.UI.Input.Preview.Injection.InjectedInputPointerInfo;u4;" +
        "enum(Windows.UI.Input.Preview.Injection.InjectedInputPointerOptions;u4);" +
        "struct(Windows.UI.Input.Preview.Injection.InjectedInputPoint;i4;i4);u4;u8)",
    ).forEach { signature ->
      assertTrue(isBlittableWinRTStruct(signature), "expected blittable: $signature")
    }
  }

  @Test
  fun `a string, a refused nested struct, an IReference or a contract marker is not`() {
    listOf(
      "struct(Windows.Storage.Search.SortEntry;string;b1)",
      "struct(Windows.Networking.NetworkOperators.ProfileUsage;u4;" +
        "struct(Windows.Foundation.DateTime;i8))",
      "struct(Windows.Web.Http.HttpProgress;enum(Windows.Web.Http.HttpProgressStage;i4);u8;" +
        "pinterface({61c17706-2d65-11e0-9ae8-d48564015472};u8);u4;u4)",
      "struct(Windows.Foundation.FoundationContract;)",
      "struct(Windows.Foundation.Point;f4;c2)",
      "struct(Windows.Foundation.Point;f4;f4",
      "struct(Windows.Foundation.Point;f4;f4)trailing",
      "rc(Windows.Media.Core.MediaSource;{e7bfb599-a09d-4c21-bcdf-20af4f86b3d9})",
    ).forEach { signature ->
      assertFalse(isBlittableWinRTStruct(signature), "expected not blittable: $signature")
    }
  }
}
