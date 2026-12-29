export const GMAIL_RE = /^[a-z0-9][a-z0-9._%+-]{0,62}[a-z0-9]@gmail\.com$/i;
export function isValidGmail(email){ const e=(email||'').trim().toLowerCase(); return GMAIL_RE.test(e) && !e.includes('..') && e.length<=254; }
export function strongEnough(pw){ if(!pw||pw.length<12||pw.length>128) return false; const c=[/[A-Z]/,/[a-z]/,/[0-9]/,/[^A-Za-z0-9]/].filter(r=>r.test(pw)).length; return c>=3; }
export function passwordScore(pw){ return [pw?.length>=12,/[A-Z]/.test(pw||''),/[a-z]/.test(pw||''),/[0-9]/.test(pw||''),/[^A-Za-z0-9]/.test(pw||'')].filter(Boolean).length; }
export function debounce(fn,ms=300){ let t; return (...a)=>{ clearTimeout(t); t=setTimeout(()=>fn(...a),ms); }; }
