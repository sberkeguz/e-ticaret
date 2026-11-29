import * as crypto from "node:crypto";
import { describe, expect, it, vi } from "vitest";

// timingSafeEqual'ın gerçekten çağrıldığını görmek için gerçek uygulamayı saran bir casus.
vi.mock("node:crypto", async (importOriginal) => {
  const actual = await importOriginal<typeof import("node:crypto")>();
  return { ...actual, timingSafeEqual: vi.fn(actual.timingSafeEqual) };
});

const { sameSecret } = await import("../src/secret-compare.js");

/** Gizli değer (form token'ı) karşılaştırması sabit sürede yapılır; uzunluk farkı doğrudan false. */
describe("sameSecret", () => {
  it("eşit değerlerde true, aynı uzunlukta farklı değerde false; ikisinde de timingSafeEqual kullanılır", () => {
    const spy = vi.mocked(crypto.timingSafeEqual);
    spy.mockClear();

    expect(sameSecret("cf-0b6c1f7e-aaaa", "cf-0b6c1f7e-aaaa")).toBe(true);
    expect(sameSecret("cf-0b6c1f7e-aaaa", "cf-0b6c1f7e-aaab")).toBe(false);

    expect(spy).toHaveBeenCalledTimes(2);
  });

  it("uzunluk farklıysa karşılaştırmadan false döner", () => {
    const spy = vi.mocked(crypto.timingSafeEqual);
    spy.mockClear();

    expect(sameSecret("cf-abc", "cf-abcd")).toBe(false);
    expect(sameSecret("cf-abcd", "cf-abc")).toBe(false);

    expect(spy).not.toHaveBeenCalled();
  });

  it("boş ya da eksik değer hiçbir zaman eşleşmez", () => {
    expect(sameSecret("", "")).toBe(false);
    expect(sameSecret(null, "x")).toBe(false);
    expect(sameSecret("x", undefined)).toBe(false);
    expect(sameSecret(null, null)).toBe(false);
  });

  it("bayt uzunluğuna bakar (çok baytlı karakter karakter sayısını şaşırtmaz)", () => {
    expect(sameSecret("ğ", "gg")).toBe(false);
    expect(sameSecret("ğ", "ğ")).toBe(true);
  });
});
