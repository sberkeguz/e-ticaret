import { useCallback } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { loginPath } from "./loginRedirect";
import { isLoggedIn } from "./session";

/**
 * Girişli işlemler (sepet, favori, satın alma) için: misafirse işlem yapılmaz, giriş sayfasına
 * şu anki yolla (?next=) gidilir; girişliyse işlem hemen çalışır.
 */
export default function useLoginGate(): (action: () => void) => void {
    const navigate = useNavigate();
    const location = useLocation();
    return useCallback((action: () => void) => {
        if (isLoggedIn()) {
            action();
            return;
        }
        void navigate(loginPath(location.pathname + location.search));
    }, [navigate, location.pathname, location.search]);
}
