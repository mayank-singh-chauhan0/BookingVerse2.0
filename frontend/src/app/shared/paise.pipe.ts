import { Pipe, PipeTransform } from '@angular/core';

const RUPEES = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR' });

/**
 * 25000 (paise) → "₹250.00". Money stays an integer number of paise everywhere,
 * as in the backend (no floating-point rounding errors). It only becomes
 * rupees here, for display.
 */
@Pipe({ name: 'paise' })
export class PaisePipe implements PipeTransform {
  transform(paise: number | null | undefined): string {
    return paise == null ? '–' : RUPEES.format(paise / 100);
  }
}
