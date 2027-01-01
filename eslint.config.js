import js from '@eslint/js';
import tseslint from 'typescript-eslint';

export default tseslint.config(
  {
    ignores: [
      '**/dist/**',
      '**/node_modules/**',
      'skills/**',
      'data/**',
      'vendor/**',
      '.toolchain/**',
      // 安卓构建产物（测试报告里的 js）
      'apps/android/**',
      // 主人下载的外部参考工程：不属于本项目，不参与本仓的 lint / format
      'OpenDots-main/**',
    ],
  },
  js.configs.recommended,
  ...tseslint.configs.strict,
  {
    rules: {
      '@typescript-eslint/consistent-type-imports': 'error',
      '@typescript-eslint/no-unused-vars': [
        'error',
        { argsIgnorePattern: '^_', varsIgnorePattern: '^_', ignoreRestSiblings: true },
      ],
      'no-console': 'error',
      eqeqeq: ['error', 'always'],
    },
  },
  {
    // CLI 入口与命令行脚本需要向终端输出
    files: ['apps/hearthd/src/cli.ts', 'apps/phone-dsh/src/main.ts', 'scripts/**'],
    rules: { 'no-console': 'off' },
  },
  {
    // 纯 Node 跑的 .mjs 脚本（评测链路驱动等）：不在 tsconfig 里，no-undef 会误报 Node 内置全局；
    // `x != null` 是 undefined/null 同义的惯用判缺，用 eqeqeq 官方 null:'ignore' 放行；清理路径允许空 catch。
    // 只影响脚本目录的 lint 口径，不改任何产品代码规则，也不改评测判定口径（R09 登记）。
    files: ['scripts/**/*.mjs'],
    languageOptions: {
      globals: {
        process: 'readonly',
        console: 'readonly',
        fetch: 'readonly',
        setTimeout: 'readonly',
        clearTimeout: 'readonly',
        URL: 'readonly',
        TextDecoder: 'readonly',
        AbortController: 'readonly',
      },
    },
    rules: {
      eqeqeq: ['error', 'always', { null: 'ignore' }],
      'no-empty': ['error', { allowEmptyCatch: true }],
      '@typescript-eslint/no-unused-vars': [
        'error',
        { argsIgnorePattern: '^_', varsIgnorePattern: '^_', caughtErrors: 'none', ignoreRestSiblings: true },
      ],
    },
  },
  {
    // 测试里断言前取值用 `!` 是惯用写法：不存在时测试本身就会失败
    files: ['**/test/**/*.ts'],
    rules: { '@typescript-eslint/no-non-null-assertion': 'off' },
  },
);
