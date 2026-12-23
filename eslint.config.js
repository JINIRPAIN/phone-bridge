import firebaseRulesPlugin from '@firebase/eslint-plugin-security-rules';

const recommended = firebaseRulesPlugin.configs['flat/recommended'];

export default [
  {
    ignores: ['dist/**/*', 'public/**/*', 'node_modules/**/*', 'android-app/**/*'],
  },
  ...(Array.isArray(recommended) ? recommended : [recommended]),
];
