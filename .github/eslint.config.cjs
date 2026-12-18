'use strict';

module.exports = [
  {
    ignores: [
      'app/android/src/main/assets/translation/transformers.min.js',
      'app/android/src/main/assets/scripts/eruda.min.js',
      'app/android/src/main/assets/markdown/*.min.js',
    ],
  },
  require('@eslint/js').configs.recommended,
  {
    files: ['**/*.{js,jsx,cjs,mjs,ts,tsx}'],
    languageOptions: {
      ecmaVersion: 2022,
      sourceType: 'module',
      globals: {
        ...require('globals').browser,
        ...require('globals').node,
        ...require('globals').es2021,
      },
    },
  },
  {
    files: ['**/*.{ts,tsx}'],
    languageOptions: {
      parser: require('@typescript-eslint/parser'),
      parserOptions: { ecmaFeatures: { jsx: true } },
    },
  },
];
