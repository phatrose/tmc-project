import React from 'react';
import { createRoot } from 'react-dom/client';
import App from './App.jsx';
import './style.css';
import './styles/module-theme.css';
import './styles/shadcn.css';
import './styles/premium.css';
import './styles/login-auth.css';
import './styles/animation.css';
import './styles/shadows.css';
import './styles/overflow-fix.css';
import './styles/theme-fix.css';
import './styles/mobile.css';
import AppErrorBoundary from './components/AppErrorBoundary.jsx';

/**
 * HÆ¯á»šNG DáºªN TRIá»‚N KHAI:
 * - Äáº§u vÃ o/vai trÃ²: Äiá»ƒm mount React vÃ o pháº§n tá»­ root trong index.html.
 * - Cáº§n lÃ m: Bá»• sung provider/router/error boundary khi Ä‘Ã£ chá»‘t cáº¥u trÃºc chung, trÃ¡nh gá»i nghiá»‡p vá»¥ trong entry point.
 * - LÆ°u Ã½ bÃ n giao: Giá»¯ StrictMode vÃ  dá»n cleanup trong effect cá»§a component Ä‘á»ƒ trÃ¡nh request/timer láº·p khi phÃ¡t triá»ƒn.
 */

// PHá»¤ TRÃCH: Task 8.
createRoot(document.getElementById('root')).render(<React.StrictMode><AppErrorBoundary><App /></AppErrorBoundary></React.StrictMode>);
