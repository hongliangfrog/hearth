/** 信号类型（contracts/signals/README.md）。 */
export type SignalKind = 'parcel' | 'bill' | 'payment' | 'trip' | 'appointment' | 'otp' | 'other';

export type ParcelState = 'arrived' | 'delivering' | 'signed';

export interface ParcelFields {
  code?: string;
  station?: string;
  carrier?: string;
  tracking?: string;
  state: ParcelState;
}

export interface BillFields {
  issuer?: string;
  amount?: number;
  /** 本地日期 YYYY-MM-DD */
  dueDate?: string;
  cardTail?: string;
}

export interface PaymentFields {
  direction: 'out' | 'in';
  amount: number;
  merchant?: string;
  cardTail?: string;
  balance?: number;
}

export interface TripFields {
  mode: 'train' | 'flight';
  number: string;
  /** 本地时间 YYYY-MM-DD HH:mm */
  departAt?: string;
  from?: string;
  to?: string;
  seat?: string;
  gate?: string;
}

export interface AppointmentFields {
  org?: string;
  /** 本地时间 YYYY-MM-DD HH:mm */
  at?: string;
  dept?: string;
}

export type Extraction =
  | { kind: 'parcel'; fields: ParcelFields }
  | { kind: 'bill'; fields: BillFields }
  | { kind: 'payment'; fields: PaymentFields }
  | { kind: 'trip'; fields: TripFields }
  | { kind: 'appointment'; fields: AppointmentFields }
  | { kind: 'otp'; fields: Record<string, never> }
  | { kind: 'other'; fields: Record<string, never> };

/** 手机上报的原始信号。 */
export interface RawSignal {
  /** 设备内唯一 ID（通知 key 或短信 ID），用于幂等去重 */
  sourceId: string;
  source: 'sms' | 'notification' | 'share' | 'manual';
  /** 通知的 App 包名或短信发送号码 */
  sender?: string;
  /** 通知标题 */
  title?: string;
  text: string;
  /** 设备收到的时间（UTC ISO 8601） */
  receivedAt: string;
}
