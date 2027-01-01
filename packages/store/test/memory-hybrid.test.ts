import { describe, expect, it } from 'vitest';
import { cosine, createStore, openDatabase } from '../src/index.js';

function setup() {
  const db = openDatabase(':memory:');
  const store = createStore(db, 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: '家',
    timezone: 'Asia/Shanghai',
    ownerName: '我',
  });
  return { store, scope: { householdId: household.id, memberId: owner.id } };
}

describe('语义记忆', () => {
  it('cosine', () => {
    expect(cosine([1, 0], [1, 0])).toBeCloseTo(1);
    expect(cosine([1, 0], [0, 1])).toBeCloseTo(0);
    expect(cosine([0, 0], [1, 1])).toBe(0);
  });

  it('换个说法也能找到：关键词没命中时靠向量', () => {
    const { store, scope } = setup();
    const a = store.memories.save(scope, { content: '老婆对芒果过敏' });
    const b = store.memories.save(scope, { content: '物业电话 88886666' });
    store.memories.setEmbedding(a.id, 'emb', [1, 0, 0]);
    store.memories.setEmbedding(b.id, 'emb', [0, 1, 0]);
    // “水果禁忌”与两条记忆都没有共同关键词，只能靠向量找到
    const r = store.memories.searchHybrid(scope, '水果禁忌', [0.9, 0.1, 0], 'emb', 5);
    expect(r.map((m) => m.id)).toEqual([a.id]);
  });

  it('没有向量时退化为关键词检索', () => {
    const { store, scope } = setup();
    store.memories.save(scope, { content: '儿子在文三路小学读五年级' });
    expect(store.memories.searchHybrid(scope, '小学', undefined, 'emb', 5)).toHaveLength(1);
  });

  it('编辑内容后旧向量失效，需要补建', () => {
    const { store, scope } = setup();
    const a = store.memories.save(scope, { content: '老婆对芒果过敏' });
    store.memories.setEmbedding(a.id, 'emb', [1, 0]);
    const m = store.memories.update(scope, a.id, {
      content: '老婆对芒果和桃子过敏',
      visibility: 'household',
    });
    expect(m).toMatchObject({ content: '老婆对芒果和桃子过敏', visibility: 'household' });
    expect(store.memories.missingEmbeddings('emb').map((x) => x.id)).toEqual([a.id]);
  });

  it('不能编辑别人的记忆', () => {
    const { store, scope } = setup();
    const a = store.memories.save(scope, { content: '车牌 浙A12345', visibility: 'household' });
    const other = store.members.add(scope.householdId, { name: '老婆', role: 'adult' });
    expect(
      store.memories.update({ householdId: scope.householdId, memberId: other.id }, a.id, {
        content: 'x改',
      }),
    ).toBeUndefined();
  });

  it('缺失向量的记忆可以补建，换模型后需要重建', () => {
    const { store, scope } = setup();
    const a = store.memories.save(scope, { content: '车牌 浙A12345' });
    expect(store.memories.missingEmbeddings('emb').map((m) => m.id)).toEqual([a.id]);
    store.memories.setEmbedding(a.id, 'emb', [1, 2]);
    expect(store.memories.missingEmbeddings('emb')).toEqual([]);
    expect(store.memories.missingEmbeddings('emb-v2').map((m) => m.id)).toEqual([a.id]);
  });
});
