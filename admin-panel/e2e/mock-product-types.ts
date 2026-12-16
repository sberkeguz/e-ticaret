import type { Route } from "@playwright/test";
import type { CategoryTypeInfo, ProductTypeInfo, TypeOption, UnknownProduct } from "../src/productTypes";

/** Ürün türü (adım 15) için sahte backend durumu. */
export interface ProductTypesMock {
    options: TypeOption[];
    unknown: UnknownProduct[];
    categories: CategoryTypeInfo[];
    products: Record<number, ProductTypeInfo>;
    /** Gelen kayıt istekleri. */
    saved: { target: "product" | "category"; id: number; type: string | null }[];
}

const OPTIONS: TypeOption[] = [{ key: "gida", label: "Gıda" }, { key: "elektronik", label: "Elektronik" }, { key: "kitap", label: "Kitap" }];

export const newProductTypesMock = (overrides: Partial<ProductTypesMock> = {}): ProductTypesMock => ({
    options: OPTIONS, unknown: [], categories: [], products: {}, saved: [], ...overrides,
});

const json = (route: Route, body: unknown, status = 200) =>
    route.fulfill({ status, contentType: "application/json", body: JSON.stringify(body) });

interface TypeRequest { method: string; path: string; body: Record<string, unknown> }

export async function handleProductTypeRoute(route: Route, mock: ProductTypesMock, { method, path, body }: TypeRequest): Promise<boolean> {
    let match: RegExpMatchArray | null;
    if (method === "GET" && path === "/api/admin/product-types") {
        await json(route, mock.options);
        return true;
    }
    if (method === "GET" && path === "/api/admin/product-types/unknown") {
        await json(route, { items: mock.unknown, total: mock.unknown.length, page: 0, size: 20 });
        return true;
    }
    if (method === "GET" && path === "/api/admin/product-types/categories") {
        await json(route, mock.categories);
        return true;
    }
    if ((match = path.match(/^\/api\/admin\/products\/(\d+)\/type$/))) {
        const id = Number(match[1]);
        const current = mock.products[id] ?? { productId: id, name: `Ürün ${id}`, types: [], source: "NONE", confidence: null, adminType: null };
        if (method === "PUT") {
            const type = (body.type as string | null) ?? null;
            mock.saved.push({ target: "product", id, type });
            mock.unknown = mock.unknown.filter((p) => p.productId !== id);
            mock.products[id] = type
                ? { ...current, types: [type], source: "ADMIN", confidence: null, adminType: type }
                : { ...current, types: [], source: "NONE", confidence: null, adminType: null };
        }
        await json(route, mock.products[id] ?? current);
        return true;
    }
    if (method === "PUT" && (match = path.match(/^\/api\/admin\/categories\/(\d+)\/type$/))) {
        const id = Number(match[1]);
        const type = (body.type as string | null) ?? null;
        mock.saved.push({ target: "category", id, type });
        const category = mock.categories.find((c) => c.categoryId === id);
        if (!category) { await json(route, { code: "RESOURCE_NOT_FOUND", message: "x" }, 404); return true; }
        category.adminType = type;
        await json(route, category);
        return true;
    }
    return false;
}
