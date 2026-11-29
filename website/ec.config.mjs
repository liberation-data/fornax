import { defineEcConfig } from '@astrojs/starlight/expressive-code';

// The docs' code blocks. In a file of its own, as Starlight's <Code> needs: the colours below are functions.
export default defineEcConfig({
    themes: ['vitesse-dark', 'vitesse-light'],
    // The page's warm browns behind the code, rather than the themes' own grey and white.
    styleOverrides: {
        borderRadius: '8px',
        borderColor: ({ theme }) => (theme.type === 'dark' ? '#45321f' : '#ecdfd3'),
        codeBackground: ({ theme }) => (theme.type === 'dark' ? '#1d110b' : '#fffdfa'),
        codeFontFamily: "'JetBrains Mono', ui-monospace, monospace"
    }
});
