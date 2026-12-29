import { useEffect, useRef } from 'react';
import { useInView, useMotionValue, useSpring } from 'motion/react';
import { cn } from '../../lib/utils.js';
export function NumberTicker({ value = 0, className, decimalPlaces = 0 }) {
  const ref = useRef(null);
  const mv = useMotionValue(0);
  const spring = useSpring(mv, { damping: 28, stiffness: 55 });
  const inView = useInView(ref, { once: true, margin: '0px' });
  useEffect(() => { if (inView) mv.set(value); }, [inView, value, mv]);
  useEffect(() => spring.on('change', (v) => {
    if (ref.current) ref.current.textContent = Intl.NumberFormat('vi-VN', { minimumFractionDigits: decimalPlaces, maximumFractionDigits: decimalPlaces }).format(v);
  }), [spring, decimalPlaces]);
  return <span ref={ref} className={cn('inline-block tabular-nums', className)}>0</span>;
}
