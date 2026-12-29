import * as React from 'react';
import { cn } from '../../lib/utils.js';
function Input({ className, type, ...props }) {
  return <input type={type} data-slot="input" className={cn(
    'file:text-foreground placeholder:text-muted-foreground flex h-10 w-full min-w-0 rounded-md border border-input bg-card px-3 py-1 text-sm shadow-sm transition-[color,box-shadow] outline-none disabled:pointer-events-none disabled:cursor-not-allowed disabled:opacity-50',
    'focus-visible:border-ring focus-visible:ring-ring/40 focus-visible:ring-[3px]',
    'aria-invalid:ring-destructive/20 aria-invalid:border-destructive', className)} {...props} />;
}
export { Input };
