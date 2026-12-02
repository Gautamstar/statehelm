import { KNOWN_EVENT_TYPES, type HistoryEvent } from './events';

export interface StreamHandlers {
  onEvent: (event: HistoryEvent) => void;
  onEnd: (payload: Record<string, unknown>) => void;
  onOpen?: () => void;
  onError?: () => void;
}

/** Opens an EventSource and routes named SSE messages. Returns a close function. */
export function openStream(url: string, h: StreamHandlers): () => void {
  const source = new EventSource(url);
  let ended = false;
  const parse = (m: MessageEvent): Record<string, unknown> => {
    try {
      return JSON.parse(m.data as string);
    } catch {
      return {};
    }
  };
  for (const type of KNOWN_EVENT_TYPES) {
    source.addEventListener(type, (m) => {
      const data = parse(m as MessageEvent);
      h.onEvent({ ...data, type: typeof data.type === 'string' ? data.type : type } as HistoryEvent);
    });
  }
  source.addEventListener('connected', () => h.onOpen?.());
  source.addEventListener('end', (m) => {
    ended = true;
    h.onEnd(parse(m as MessageEvent));
    source.close();
  });
  source.onerror = () => {
    if (ended) return;
    h.onError?.();
  };
  return () => source.close();
}
