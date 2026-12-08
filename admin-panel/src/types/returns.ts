/** İade talepleri (backend: com.sarikaya.e_ticaret.returns.ReturnService). */
export type ReturnStatus = "REQUESTED" | "APPROVED" | "REJECTED" | "REFUNDED";

export interface ReturnItemView {
    orderItemId: number;
    productId: number | null;
    productName: string;
    price: number | string;
    quantity: number;
}

export interface ReturnRequestView {
    id: number;
    orderId: number;
    status: ReturnStatus;
    reason: string;
    amount: number | string;
    adminNote: string | null;
    createdAt: string;
    decidedAt: string | null;
    refundedAt: string | null;
    items: ReturnItemView[];
}

export interface ReturnableItem {
    orderItemId: number;
    productId: number | null;
    productName: string;
    price: number | string;
    quantity: number;
    returnableQuantity: number;
}

export interface OrderReturns {
    canRequest: boolean;
    blockedReason: string | null;
    deliveredAt: string | null;
    deadline: string | null;
    items: ReturnableItem[];
    requests: ReturnRequestView[];
}

export interface AdminReturnPage {
    items: ReturnRequestView[];
    total: number;
}

export const RETURN_STATUS_LABEL: Record<ReturnStatus, string> = {
    REQUESTED: "İnceleniyor",
    APPROVED: "Onaylandı",
    REJECTED: "Reddedildi",
    REFUNDED: "Para iade edildi",
};

export const RETURN_STATUS_BADGE: Record<ReturnStatus, string> = {
    REQUESTED: "badge-amber",
    APPROVED: "badge-green",
    REJECTED: "badge-gray",
    REFUNDED: "badge-green",
};

export const RETURN_REASON_MIN = 5;
export const RETURN_REASON_MAX = 500;

/** Admin iade işleminden sonra menü rozeti yeniden sayılsın diye. */
export const RETURNS_CHANGED_EVENT = "returns-changed";
