import { useState } from "react";
import { useNavigate, useSearchParams, Link } from "react-router-dom";
import { registerPath, safeNext } from "../loginRedirect";
import { setAccessToken, tokenFrom } from "../session";
import type { FormEvent } from "react";

/**
 * Girişten sonra gidilecek sayfa. Yönetici: dönüş adresi yoksa ya da yalnızca mağaza ana sayfasıysa
 * ("/home"; menüdeki "Giriş yap" bunu ekler) yönetim paneli, başka geçerli adres varsa orası.
 * Müşteri: dönüş adresi varsa orası, yoksa mağaza ana sayfası.
 */
function afterLogin(role: string, next: string | null): string {
    if (role === "ADMIN") return next && next !== "/home" ? next : "/admin";
    return next ?? "/home";
}

export default function Login() {
    const [username, setUsername] = useState("");
    const [password, setPassword] = useState("");
    const [error, setError] = useState("");
    const [loading, setLoading] = useState(false);
    const navigate = useNavigate();
    // Girişli bir işlem için gelindiyse (?next=) girişten sonra oraya dönülür; site dışı adres yok sayılır.
    const [searchParams] = useSearchParams();
    const next = safeNext(searchParams.get("next"));

    const handleLogin = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        setError("");
        setLoading(true);
        try {
            const response = await fetch("/api/auth/login", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ username, password }),
            });
            if (!response.ok) {
                const body = await response.json().catch(() => null);
                setError(body?.message || "Giriş başarısız. Bilgilerinizi kontrol edin.");
                return;
            }
            // Erişim token'ı yalnızca bellekte tutulur; yenileme token'ı sunucunun koyduğu HttpOnly çerezde.
            const token = tokenFrom(response);
            const data = await response.json();
            setAccessToken(token);
            localStorage.setItem("role", data.role);
            localStorage.setItem("username", data.username);
            void navigate(afterLogin(data.role, next));
        } catch {
            setError("Sunucuya ulaşılamadı.");
        } finally {
            setLoading(false);
        }
    };

    return (
        <main className="auth-page">
            <section className="auth-art">
                <Link className="brand-lockup" to="/home" style={{ padding: 0 }}>
                    <span className="brand-mark">E</span><span className="brand-name">E-Ticaret</span>
                </Link>
                <div className="auth-art-content">
                    <div className="eyebrow" style={{ color: "#cfd3ff" }}>ALIŞVERİŞİN YENİ HALİ</div>
                    <h1>Her güzel keşif bir adımla başlar.</h1>
                    <p>Mağazamızdaki seçkin ürünlere ulaşmak ve size özel deneyiminize devam etmek için hesabınıza giriş yapın.</p>
                </div>
                <div className="auth-art-foot">© 2026 E-Ticaret · Güvenli alışveriş deneyimi</div>
            </section>
            <section className="auth-form-side">
                <form className="auth-form" onSubmit={handleLogin}>
                    <div className="eyebrow">TEKRAR HOŞ GELDİNİZ</div>
                    <h2>Hesabınıza giriş yapın</h2>
                    <p className="auth-form-intro">Devam etmek için kullanıcı adı ve şifrenizi girin.</p>
                    {error && <p className="error-banner" role="alert">{error}</p>}
                    <div className="auth-fields">
                        <label className="field">
                            <span className="field-label">Kullanıcı adı</span>
                            <input className="input" autoComplete="username" required value={username} onChange={(event) => setUsername(event.target.value)} placeholder="Kullanıcı adınız" />
                        </label>
                        <label className="field">
                            <span className="field-label">Şifre</span>
                            <input className="input" type="password" autoComplete="current-password" required value={password} onChange={(event) => setPassword(event.target.value)} placeholder="Şifreniz" />
                        </label>
                        <button className="button button-primary" type="submit" disabled={loading} style={{ width: "100%", minHeight: 47, marginTop: 5 }}>
                            {loading ? "Giriş yapılıyor…" : "Giriş yap  →"}
                        </button>
                    </div>
                    <p className="auth-switch">Henüz hesabınız yok mu? <Link to={registerPath(next)}>Hesap oluşturun</Link></p>
                </form>
            </section>
        </main>
    );
}
