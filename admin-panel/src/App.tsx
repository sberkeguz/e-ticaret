import { lazy, Suspense } from "react";
import { Routes, Route, Navigate } from "react-router-dom";
import Login from "./pages/Login";
import Register from "./pages/Register";
import UserHome from "./pages/UserHome";
import ProtectedRoute from "./ProtectedRoute";
import ProductDetail from "./pages/ProductDetail";
import Cart from "./pages/Cart";
import Checkout from "./pages/Checkout";
import Profile from "./pages/Profile";
import MyOrders from "./pages/MyOrders";
import Favorites from "./pages/Favorites";
import GuestOrder from "./pages/GuestOrder";

// Admin sayfaları ayrı dosyalarda: müşteri mağazayı açarken admin kodunu indirmez.
const AdminPanel = lazy(() => import("./pages/AdminPanel"));
const AdminBrand = lazy(() => import("./pages/AdminBrand"));
const AdminUsers = lazy(() => import("./pages/AdminUsers"));
const AdminOrders = lazy(() => import("./pages/AdminOrders"));
const AdminCategory = lazy(() => import("./pages/AdminCategory"));
const AdminProducts = lazy(() => import("./pages/AdminProducts"));
const AdminProductForm = lazy(() => import("./pages/AdminProductForm"));
const AdminLayout = lazy(() => import("./components/AdminLayout"));
const AdminReviews = lazy(() => import("./pages/AdminReviews"));
const AdminQuestions = lazy(() => import("./pages/AdminQuestions"));
const AdminProductTypes = lazy(() => import("./pages/AdminProductTypes"));
const AdminReturns = lazy(() => import("./pages/AdminReturns"));

export default function App() {
    return (
        <Suspense fallback={<p className="section-caption" style={{ padding: 24 }}>Yükleniyor…</p>}>
        <Routes>
            <Route path="/login" element={<Login />} />
            <Route path="/register" element={<Register />} />

            <Route
                path="/admin"
                element={
                    <ProtectedRoute allowedRole="ADMIN">
                        <AdminLayout><AdminPanel /></AdminLayout>
                    </ProtectedRoute>
                }
            />

            <Route
                path="/admin/brand"
                element={
                    <ProtectedRoute allowedRole="ADMIN">
                        <AdminLayout><AdminBrand /></AdminLayout>
                    </ProtectedRoute>
                }
            />

            {/* Kategori yönetimi - sadece ADMIN */}
            <Route
                path="/admin/category"
                element={
                    <ProtectedRoute allowedRole="ADMIN">
                        <AdminLayout><AdminCategory /></AdminLayout>
                    </ProtectedRoute>
                }
            />

            <Route
                path="/admin/orders"
                element={
                    <ProtectedRoute allowedRole="ADMIN">
                        <AdminLayout><AdminOrders /></AdminLayout>
                    </ProtectedRoute>
                }
            />

            <Route
                path="/admin/users"
                element={
                    <ProtectedRoute allowedRole="ADMIN">
                        <AdminLayout><AdminUsers /></AdminLayout>
                    </ProtectedRoute>
                }
            />

            <Route
                path="/admin/products"
                element={
                    <ProtectedRoute allowedRole="ADMIN">
                        <AdminLayout><AdminProducts /></AdminLayout>
                    </ProtectedRoute>
                }
            />

            <Route
                path="/admin/products/new"
                element={
                    <ProtectedRoute allowedRole="ADMIN">
                        <AdminLayout><AdminProductForm /></AdminLayout>
                    </ProtectedRoute>
                }
            />

            <Route
                path="/admin/products/:id/edit"
                element={
                    <ProtectedRoute allowedRole="ADMIN">
                        <AdminLayout><AdminProductForm /></AdminLayout>
                    </ProtectedRoute>
                }
            />

            <Route path="/admin/reviews" element={<ProtectedRoute allowedRole="ADMIN"><AdminLayout><AdminReviews /></AdminLayout></ProtectedRoute>} />
            <Route path="/admin/questions" element={<ProtectedRoute allowedRole="ADMIN"><AdminLayout><AdminQuestions /></AdminLayout></ProtectedRoute>} />
            <Route path="/admin/product-types" element={<ProtectedRoute allowedRole="ADMIN"><AdminLayout><AdminProductTypes /></AdminLayout></ProtectedRoute>} />
            <Route path="/admin/returns" element={<ProtectedRoute allowedRole="ADMIN"><AdminLayout><AdminReturns /></AdminLayout></ProtectedRoute>} />

            {/* Mağaza vitrini ve ürün detayı misafire de açık; girişli işlemler giriş sayfasına yönlendirir. */}
            <Route path="/home" element={<UserHome />} />
            <Route path="/product/:id" element={<ProductDetail />} />

            {/* Sepet ve ödeme misafire de açık (misafir alışverişi); misafir siparişi gizli bağlantıyla izlenir. */}
            <Route path="/cart" element={<Cart />} />
            <Route path="/checkout" element={<Checkout />} />
            <Route path="/track/:id" element={<GuestOrder />} />

            <Route
                path="/profile"
                element={
                    <ProtectedRoute>
                        <Profile />
                    </ProtectedRoute>
                }
            />

            <Route path="/orders" element={<ProtectedRoute><MyOrders /></ProtectedRoute>} />
            <Route path="/favorites" element={<ProtectedRoute><Favorites /></ProtectedRoute>} />

            {/* Kök adres ve bilinmeyen adresler herkes için mağazaya gider (yönetici girişte /admin'e gider). */}
            <Route path="*" element={<Navigate to="/home" replace />} />
        </Routes>
        </Suspense>
    );
}