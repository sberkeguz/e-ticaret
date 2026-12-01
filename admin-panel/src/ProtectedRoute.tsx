import { Navigate, useLocation } from "react-router-dom";
import { loginPath } from "./loginRedirect";
import { isLoggedIn } from "./session";
import type { ReactNode } from "react";
import type { Role } from "./types/api";

export default function ProtectedRoute({ children, allowedRole }: { children: ReactNode; allowedRole?: Role }) {
    const role = localStorage.getItem("role");
    const location = useLocation();

    // Giriş yapılmamış: girişten sonra bu sayfaya dönülsün diye yol ?next= ile verilir.
    if (!isLoggedIn()) return <Navigate to={loginPath(location.pathname + location.search)} replace />;

    // Rol uymuyor (ör. USER, /admin'e girmeye çalışıyor)
    if (allowedRole && role !== allowedRole) return <Navigate to="/home" replace />;

    return children;
}