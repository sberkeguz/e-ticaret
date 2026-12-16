// Yönetici: ürün türü (adım 15). Sunucu: AdminProductTypeController. Tür sırası: admin'in ürüne seçimi >
// kategori (admin seçimi ya da kategori adı) > yapay zekâ (ürün adından) > belirsiz.

import { request } from "./reviews";

export type TypeSource = "ADMIN" | "CATEGORY" | "AI" | "NONE";
export interface TypeOption { key: string; label: string }
export interface ProductTypeInfo {
    productId: number; name: string; types: string[]; source: TypeSource; confidence: number | null; adminType: string | null;
}
export interface CategoryTypeInfo { categoryId: number; name: string; adminType: string | null; fromName: string[] }
export interface UnknownProduct { productId: number; name: string; active: boolean; categories: string[] }
export interface UnknownPage { items: UnknownProduct[]; total: number; page: number; size: number }

export const SOURCE_LABEL: Record<TypeSource, string> = {
    ADMIN: "sizin seçiminiz",
    CATEGORY: "kategoriden",
    AI: "yapay zekâ tahmini",
    NONE: "belirsiz",
};

const MESSAGES: Record<string, string> = {
    RESOURCE_NOT_FOUND: "Ürün ya da kategori bulunamadı.",
};

const json = (type: string | null): RequestInit => ({
    method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ type }),
});

export const fetchTypeOptions = () => request<TypeOption[]>("/api/admin/product-types", {}, MESSAGES);
export const fetchProductType = (id: number | string) => request<ProductTypeInfo>(`/api/admin/products/${id}/type`, {}, MESSAGES);
export const setProductType = (id: number | string, type: string | null) =>
    request<ProductTypeInfo>(`/api/admin/products/${id}/type`, json(type), MESSAGES);
export const fetchCategoryTypes = () => request<CategoryTypeInfo[]>("/api/admin/product-types/categories", {}, MESSAGES);
export const setCategoryType = (id: number, type: string | null) =>
    request<CategoryTypeInfo>(`/api/admin/categories/${id}/type`, json(type), MESSAGES);
export const fetchUnknownProducts = (page: number) =>
    request<UnknownPage>(`/api/admin/product-types/unknown?page=${page}&size=20`, {}, MESSAGES);

/** Tür anahtarlarını görünen adlara çevirir ("gida" → "Gıda"). */
export function typeLabels(keys: string[], options: TypeOption[]): string {
    return keys.map((k) => options.find((o) => o.key === k)?.label ?? k).join(", ");
}
