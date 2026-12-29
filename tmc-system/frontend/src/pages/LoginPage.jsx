// Đăng nhập / đăng ký Gmail / quên mật khẩu — TMC Control Room.
// Ảnh nền trang đăng nhập đổi được bởi quản trị (URL hoặc upload, lưu DB);
// mặc định là pattern/gradient Control Room, không dùng ảnh generic.
import React, { useEffect, useRef, useState } from 'react';
import {
  login as loginApi, registerAccount, resendVerification, verifyEmail,
  forgotPassword, resetPassword, getLoginAppearance,
  setLoginAppearanceUrl, uploadLoginAppearance, clearLoginAppearance,
} from '../api.js';
import { getSession } from '../session.js';
export { getSession, setSession, clearSession } from '../session.js';
import { Button } from '../components/ui/button.jsx';
import { Input } from '../components/ui/input.jsx';
import { Label } from '../components/ui/label.jsx';
import { Tabs, TabsList, TabsTrigger, TabsContent } from '../components/ui/tabs.jsx';
import { Eye, EyeOff, ImagePlus, KeyRound, Link2, Lock, Mail, ShieldCheck, Trash2, User } from 'lucide-react';

import { GMAIL_RE, strongEnough, passwordScore } from '../lib/authValidation.js';
const handledTokens = new Set();

function hashParams() {
  const hash = window.location.hash || '';
  const q = hash.indexOf('?');
  return q >= 0 ? new URLSearchParams(hash.slice(q + 1)) : new URLSearchParams();
}

function PasswordField({ id, label, value, onChange, autoComplete, disabled }) {
  const [show, setShow] = useState(false);
  return (
    <div className="auth-field">
      <Label htmlFor={id}>{label}</Label>
      <div className="password-wrap">
        <Lock size={16} className="auth-field-icon" aria-hidden="true" />
        <Input id={id} name={id} type={show ? 'text' : 'password'} value={value}
          onChange={(e) => onChange(e.target.value)} autoComplete={autoComplete}
          placeholder="••••••••••••" required disabled={disabled} />
        <Button type="button" variant="ghost" size="sm" className="password-toggle"
          onClick={() => setShow((v) => !v)} disabled={disabled}
          aria-label={show ? 'Ẩn mật khẩu' : 'Hiện mật khẩu'}>
          {show ? <EyeOff size={16} /> : <Eye size={16} />}
        </Button>
      </div>
    </div>
  );
}

export default function LoginPage({ onLoginSuccess }) {
  const [tab, setTab] = useState('login');
  const [mode, setMode] = useState('tabs'); // tabs | forgot | resend | reset
  const [resetToken, setResetToken] = useState('');
  const [appearance, setAppearance] = useState(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [devPreview, setDevPreview] = useState('');
  const [toast, setToast] = useState('');
  const [remember, setRemember] = useState(() => { try { return localStorage.getItem('tmc-remember-user') !== null; } catch { return false; } });
  const [username, setUsername] = useState(() => { try { return localStorage.getItem('tmc-remember-user') || ''; } catch { return ''; } });
  const [password, setPassword] = useState('');
  const [regName, setRegName] = useState('');
  const [regEmail, setRegEmail] = useState('');
  const [regPassword, setRegPassword] = useState('');
  const [regConfirm, setRegConfirm] = useState('');
  const [emailOnly, setEmailOnly] = useState('');
  const [newPassword, setNewPassword] = useState('');
  const [newConfirm, setNewConfirm] = useState('');
  const [imageUrlInput, setImageUrlInput] = useState('');
  const fileRef = useRef(null);
  const session = getSession();
  const isAdmin = Boolean(session?.actor?.roles?.includes('ADMIN'));

  async function refreshAppearance() {
    try { setAppearance(await getLoginAppearance()); } catch { /* giữ mặc định */ }
  }
  useEffect(() => { refreshAppearance(); }, []);

  useEffect(() => {
    const params = hashParams();
    const verifyToken = params.get('verifyToken');
    const reset = params.get('resetToken');
    if (reset) { setResetToken(reset); setMode('reset'); return; }
    if (verifyToken && !handledTokens.has(verifyToken)) {
      handledTokens.add(verifyToken);
      setLoading(true);
      verifyEmail(verifyToken)
        .then((res) => { setNotice(res.message); setTab('login'); })
        .catch((err) => setError(err.message || 'Xác minh email không thành công.'))
        .finally(() => {
          setLoading(false);
          window.history.replaceState(null, '', '#/login');
        });
    }
  }, []);

  function fail(err, fallback) { setError(err?.message || fallback); }
  function switchMode(next) { setMode(next); setError(''); setNotice(''); setDevPreview(''); }
  function showToast(msg) { setToast(msg); window.setTimeout(() => setToast(''), 4200); }
  useEffect(() => {
    const onKey = (e) => { if (e.key === 'Escape' && mode !== 'tabs') switchMode('tabs'); };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [mode]);
  const regEmailValid = GMAIL_RE.test(regEmail.trim().toLowerCase()) && !regEmail.includes('..');
  const pwScore = passwordScore(regPassword);

  async function handleLogin(e) {
    e.preventDefault(); setError(''); setNotice(''); setLoading(true);
    const pwd = password; setPassword('');
    try {
      await loginApi(username.trim(), pwd);
      try { if (remember) localStorage.setItem('tmc-remember-user', username.trim()); else localStorage.removeItem('tmc-remember-user'); } catch { /* bỏ qua */ }
      const current = getSession();
      if (!current || !current.accessToken) throw new Error('Phản hồi phiên đăng nhập không hợp lệ.');
      if (typeof onLoginSuccess === 'function') onLoginSuccess(current);
      else window.location.hash = '/home';
    } catch (err) { fail(err, 'Đăng nhập không thành công.'); }
    finally { setLoading(false); }
  }

  async function handleRegister(e) {
    e.preventDefault(); setError(''); setNotice('');
    const email = regEmail.trim().toLowerCase();
    if (!GMAIL_RE.test(email) || email.includes('..')) { setError('Chỉ chấp nhận địa chỉ Gmail hợp lệ dạng ten@gmail.com.'); return; }
    if (!strongEnough(regPassword)) { setError('Mật khẩu cần tối thiểu 12 ký tự, gồm ít nhất 3 trong 4 nhóm: chữ hoa, chữ thường, số, ký tự đặc biệt.'); return; }
    if (regPassword !== regConfirm) { setError('Mật khẩu nhập lại chưa khớp.'); return; }
    setLoading(true);
    try {
      const res = await registerAccount(email, regName.trim(), regPassword);
      setRegPassword(''); setRegConfirm('');
      setNotice(res.message); if (res.devPreviewUrl) setDevPreview(res.devPreviewUrl); showToast('Đăng ký thành công'); setUsername(email); if (!res.devPreviewUrl) setTab('login');
    } catch (err) { fail(err, 'Đăng ký không thành công.'); }
    finally { setLoading(false); }
  }

  async function handleEmailOnly(e) {
    e.preventDefault(); setError(''); setNotice(''); setLoading(true);
    try {
      const res = mode === 'forgot'
        ? await forgotPassword(emailOnly.trim())
        : await resendVerification(emailOnly.trim());
      setNotice(res.message); if (res.devPreviewUrl) setDevPreview(res.devPreviewUrl); showToast('Đã ghi nhận yêu cầu');
    } catch (err) { fail(err, 'Không gửi được yêu cầu.'); }
    finally { setLoading(false); }
  }

  async function handleReset(e) {
    e.preventDefault(); setError(''); setNotice('');
    if (!strongEnough(newPassword)) { setError('Mật khẩu cần tối thiểu 12 ký tự, gồm ít nhất 3 trong 4 nhóm: chữ hoa, chữ thường, số, ký tự đặc biệt.'); return; }
    if (newPassword !== newConfirm) { setError('Mật khẩu nhập lại chưa khớp.'); return; }
    setLoading(true);
    try {
      const res = await resetPassword(resetToken, newPassword);
      setNewPassword(''); setNewConfirm(''); setResetToken('');
      window.history.replaceState(null, '', '#/login');
      setNotice(res.message); showToast('Đặt lại mật khẩu thành công'); switchMode('tabs'); setTab('login');
    } catch (err) { fail(err, 'Đặt lại mật khẩu không thành công.'); }
    finally { setLoading(false); }
  }

  async function adminAction(action) {
    setError(''); setNotice(''); setLoading(true);
    try {
      const res = await action();
      setAppearance(res);
      setNotice('Đã cập nhật ảnh trang đăng nhập.');
    } catch (err) { fail(err, 'Không cập nhật được ảnh đăng nhập.'); }
    finally { setLoading(false); }
  }

  const customImage = appearance?.imageUrl || null;
  return (
    <section className="login-shell auth-shell">
      <div className={`login-intro auth-intro${customImage ? ' has-custom-image' : ''}`}>
        {customImage && <img className="auth-intro-image" src={customImage} alt="" aria-hidden="true" />}
        <div className="auth-intro-overlay" aria-hidden="true" />
        <svg className="auth-waves" viewBox="0 0 600 600" preserveAspectRatio="none" aria-hidden="true">
          <circle cx="520" cy="60" r="150" fill="none" stroke="rgba(255,255,255,.14)" strokeWidth="1.5" />
          <circle cx="520" cy="60" r="105" fill="none" stroke="rgba(183,237,101,.35)" strokeWidth="1.5" />
          <circle cx="70" cy="560" r="130" fill="none" stroke="rgba(255,255,255,.12)" strokeWidth="1.5" />
          <path d="M-20 470 C140 410 260 530 420 470 S620 400 660 440" fill="none" stroke="rgba(255,255,255,.18)" strokeWidth="2" />
          <path d="M-20 510 C140 450 260 570 420 510 S620 440 660 480" fill="none" stroke="rgba(183,237,101,.30)" strokeWidth="2" />
        </svg>
        <div className="auth-intro-content">
          <div className="login-brand-row">
            <img src="/brand/tmc-mark.svg" alt="" className="login-logo-full" width="48" height="48" /><span className="auth-brand-name">TMC <small>SYSTEM</small></span>
          </div>
          <h1>Chào mừng đến với TMC</h1>
          <p>Kiểm soát cổng &amp; chấm công.</p>
        </div>
      </div>

      <div className="login-form-area">
        <div className="login-form-panel auth-panel">
          {mode === 'tabs' && (
            <Tabs value={tab} onValueChange={(v) => { setTab(v); setError(''); }} className="auth-tabs">
              <TabsList className="auth-tabs-list">
                <TabsTrigger value="login">Đăng nhập</TabsTrigger>
                <TabsTrigger value="register">Đăng ký</TabsTrigger>
              </TabsList>
              <TabsContent value="login">
                <form onSubmit={handleLogin} aria-busy={loading}>
                  <div className="auth-field">
                    <Label htmlFor="username">Tên đăng nhập hoặc Gmail</Label>
                    <div className="password-wrap">
                      <User size={16} className="auth-field-icon" aria-hidden="true" />
                      <Input id="username" name="username" value={username}
                        onChange={(e) => setUsername(e.target.value)} autoComplete="username"
                        placeholder="Nhập tên đăng nhập hoặc Gmail" required disabled={loading} autoFocus />
                    </div>
                  </div>
                  <PasswordField id="password" label="Mật khẩu" value={password}
                    onChange={setPassword} autoComplete="current-password" disabled={loading} />
                  <div className="auth-remember-row">
                    <label className="auth-remember">
                      <input type="checkbox" checked={remember} onChange={(e) => setRemember(e.target.checked)} disabled={loading} />
                      Ghi nhớ đăng nhập
                    </label>
                    <button type="button" className="auth-text-btn" onClick={() => switchMode('forgot')}>Quên mật khẩu?</button>
                  </div>
                  <Button className="primary-button" type="submit" disabled={loading}>
                    {loading ? 'Đang xác thực…' : 'Đăng nhập'}
                  </Button>
                  <p className="auth-switch">Chưa có tài khoản? <button type="button" onClick={() => setTab('register')}>Đăng ký ngay</button></p>
                  <p className="auth-switch auth-switch-sub"><button type="button" onClick={() => switchMode('resend')}>Gửi lại email xác minh</button></p>
                </form>
              </TabsContent>
              <TabsContent value="register">
                <form onSubmit={handleRegister} aria-busy={loading}>
                  <div className="auth-field">
                    <Label htmlFor="regName">Tên hiển thị</Label>
                    <div className="password-wrap">
                      <User size={16} className="auth-field-icon" aria-hidden="true" />
                      <Input id="regName" value={regName} onChange={(e) => setRegName(e.target.value)}
                        autoComplete="name" placeholder="Nguyễn Văn A" required disabled={loading} />
                    </div>
                  </div>
                  <div className="auth-field">
                    <Label htmlFor="regEmail">Gmail</Label>
                    <div className="password-wrap">
                      <Mail size={16} className="auth-field-icon" aria-hidden="true" />
                      <Input id="regEmail" type="email" value={regEmail}
                        onChange={(e) => setRegEmail(e.target.value)} autoComplete="email"
                        placeholder="ten@gmail.com" required disabled={loading} />
                    </div>
                  </div>
                  {regEmail && <p className={regEmailValid ? 'auth-hint ok' : 'auth-hint bad'} role="status">{regEmailValid ? '✓ Gmail hợp lệ' : 'Chỉ chấp nhận Gmail dạng ten@gmail.com'}</p>}
                  <PasswordField id="regPassword" label="Mật khẩu (tối thiểu 12 ký tự)" value={regPassword}
                    onChange={setRegPassword} autoComplete="new-password" disabled={loading} />
                  {regPassword && <div className="auth-pw-meter" aria-label={`Độ mạnh mật khẩu ${pwScore}/5`}><span style={{ width: `${pwScore * 20}%` }} /></div>}
                  {regPassword && <p className={strongEnough(regPassword) ? 'auth-hint ok' : 'auth-hint bad'}>{strongEnough(regPassword) ? '✓ Mật khẩu đủ mạnh' : 'Cần ≥12 ký tự, ít nhất 3/4 nhóm: hoa, thường, số, ký tự đặc biệt'}</p>}
                  <PasswordField id="regConfirm" label="Nhập lại mật khẩu" value={regConfirm}
                    onChange={setRegConfirm} autoComplete="new-password" disabled={loading} />
                  {regConfirm && regPassword !== regConfirm && <p className="auth-hint bad">Mật khẩu nhập lại chưa khớp</p>}
                  <Button className="primary-button" type="submit" disabled={loading || !regEmailValid || !strongEnough(regPassword) || regPassword !== regConfirm}>
                    {loading ? 'Đang đăng ký…' : 'Đăng ký'}
                  </Button>
                  <p className="auth-switch">Đã có tài khoản? <button type="button" onClick={() => setTab('login')}>Đăng nhập</button></p>
                </form>
              </TabsContent>
            </Tabs>
          )}

          {(mode === 'forgot' || mode === 'resend') && (
            <>
              <h2>{mode === 'forgot' ? 'Quên mật khẩu' : 'Gửi lại email xác minh'}</h2>
              <p className="login-panel-sub">
                {mode === 'forgot'
                  ? 'Nhập Gmail, hệ thống sẽ gửi liên kết đặt lại mật khẩu.'
                  : 'Nhập Gmail để nhận liên kết xác minh mới.'}
              </p>
              <form onSubmit={handleEmailOnly} aria-busy={loading}>
                <div className="auth-field">
                  <Label htmlFor="emailOnly">Gmail</Label>
                  <div className="password-wrap">
                    <Mail size={16} className="auth-field-icon" aria-hidden="true" />
                    <Input id="emailOnly" type="email" value={emailOnly}
                      onChange={(e) => setEmailOnly(e.target.value)} autoComplete="email"
                      placeholder="ten@gmail.com" required disabled={loading} />
                  </div>
                </div>
                <Button className="primary-button" type="submit" disabled={loading}>
                  <KeyRound size={16} aria-hidden="true" /> {loading ? 'Đang gửi…' : 'Gửi liên kết'}
                </Button>
                <div className="auth-links">
                  <button type="button" onClick={() => switchMode('tabs')}>← Quay lại đăng nhập</button>
                </div>
              </form>
            </>
          )}

          {mode === 'reset' && (
            <>
              <h2>Đặt mật khẩu mới</h2>
              <form onSubmit={handleReset} aria-busy={loading}>
                <PasswordField id="newPassword" label="Mật khẩu mới (tối thiểu 12 ký tự)" value={newPassword}
                  onChange={setNewPassword} autoComplete="new-password" disabled={loading} />
                <PasswordField id="newConfirm" label="Nhập lại mật khẩu mới" value={newConfirm}
                  onChange={setNewConfirm} autoComplete="new-password" disabled={loading} />
                <Button className="primary-button" type="submit" disabled={loading}>
                  {loading ? 'Đang đặt lại…' : 'Đặt mật khẩu mới'}
                </Button>
                <div className="auth-links">
                  <button type="button" onClick={() => switchMode('tabs')}>← Quay lại đăng nhập</button>
                </div>
              </form>
            </>
          )}

          {devPreview && <div className="notice auth-notice auth-dev-preview" role="status">
            <strong>Local Dev Mailer (chỉ môi trường dev):</strong>{' '}
            <a href={devPreview}>Mở liên kết xác minh / đặt lại mật khẩu</a>
            <small>SMTP chưa cấu hình nên hệ thống hiện liên kết tại đây và trong log máy chủ [DEV-MAIL].</small>
          </div>}
          {toast && <div className="auth-toast" role="status" aria-live="polite">{toast}</div>}
          {error && <div className="notice error auth-notice" role="alert">{error}</div>}
          {notice && <div className="notice auth-notice auth-notice-ok" role="status" aria-live="polite">
            <ShieldCheck size={16} aria-hidden="true" /> {notice}</div>}

          {isAdmin && (
            <div className="auth-admin-appearance">
              <h3><ImagePlus size={16} aria-hidden="true" /> Ảnh trang đăng nhập (quản trị)</h3>
              <div className="auth-admin-row">
                <Input value={imageUrlInput} onChange={(e) => setImageUrlInput(e.target.value)}
                  placeholder="https://…/anh-dang-nhap.jpg" aria-label="URL ảnh đăng nhập" disabled={loading} />
                <Button type="button" variant="outline" disabled={loading || !imageUrlInput.trim()}
                  onClick={() => adminAction(() => setLoginAppearanceUrl(imageUrlInput.trim()))}>
                  <Link2 size={15} aria-hidden="true" /> Lưu URL
                </Button>
              </div>
              <div className="auth-admin-row">
                <input ref={fileRef} type="file" accept="image/jpeg,image/png,image/webp" className="auth-file"
                  aria-label="Chọn file ảnh đăng nhập" disabled={loading}
                  onChange={(e) => { const f = e.target.files?.[0]; if (f) adminAction(() => uploadLoginAppearance(f)); e.target.value = ''; }} />
                <Button type="button" variant="outline" disabled={loading}
                  onClick={() => adminAction(() => clearLoginAppearance())}>
                  <Trash2 size={15} aria-hidden="true" /> Về mặc định
                </Button>
              </div>
            </div>
          )}

        </div>
      </div>
    </section>
  );
}
