import type { Migration } from '../migrations.js';

/** E2b：media_item 增加看图抽取结果（EVOLUTION_DESIGN §2.3）。原图不落盘，只存摘要和字段。 */
export const v26Vision: Migration = {
  version: 26,
  name: 'vision',
  sql: `
ALTER TABLE media_item ADD COLUMN image_type TEXT;
ALTER TABLE media_item ADD COLUMN extract_json TEXT;
ALTER TABLE media_item ADD COLUMN summary TEXT;
ALTER TABLE media_item ADD COLUMN phash TEXT;
ALTER TABLE media_item ADD COLUMN life_event_id TEXT;
ALTER TABLE media_item ADD COLUMN local_uri_hint TEXT;
`,
};
