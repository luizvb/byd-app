# Song Plus Companion — Web PWA

Painel remoto web e PWA para o **BYD Song Plus DM-i 2024** com telemetria em tempo real, histórico de autonomia e recargas, mapas de rotas, câmeras AVM, controles completos (clima, bancos, condução DM-i/ADAS e carroceria) e central de exportação.

## Deploy rápido na Vercel

1. Acesse [vercel.com/new](https://vercel.com/new) e importe o repositório `luizvb/byd-app`.
2. Configure **Root Directory** como `web`.
3. O **Framework Preset** (`Vite`), comando de build (`npm run build`), saída (`dist`) e rewrites SPA são detectados automaticamente via [`vercel.json`](./vercel.json).
4. Clique em **Deploy**.

### Desenvolvimento local

```bash
cd web
npm install
npm run dev
```

## Como conectar ao carro pela URL HTTPS (Vercel)

Por padrão o painel inicia em **Modo Demo**. Para conectar ao seu veículo, abra a aba **Opções** (ou acesse o site com os parâmetros de pareamento `?pair=songplus://pair?...`):

### 1. Nuvem / Internet (Firebase RTDB) — recomendado para acesso de qualquer lugar
- Funciona direto sobre **HTTPS** sem bloqueio de mixed content.
- Informe a URL do Firebase Realtime Database (ex.: `https://seu-projeto-default-rtdb.firebaseio.com/songplus`) e o token de autenticação, ou cole o link `songplus://pair?...` gerado no app do carro em **Pareamento Rápido**.
- Ideal para telemetria contínua, histórico, snapshots e comandos remotos de qualquer rede móvel.

### 2. Direto / Túnel HTTPS (Cloudflare Tunnel ou Tailscale HTTPS)
- Navegadores bloqueiam requisições para IPs `http://` locais quando o painel está aberto em `https://` (*Mixed Content*). Para conexão direta a partir da Vercel, exponha o servidor do carro com um túnel **HTTPS** (ex.: `https://seu-carro.trycloudflare.com` ou MagicDNS + `tailscale serve`).
- **Importante (CORS):** no aplicativo instalado na multimídia do carro, abra **Configurações → Conectividade → Origens Web Permitidas (CORS)** e adicione a origem exata do seu deploy na Vercel (ex.: `https://seu-app.vercel.app`). A aba **Opções** exibe e permite copiar a origem atual em 1 toque.
- Libera recursos exclusivos de conexão direta: stream MJPEG ao vivo das câmeras, detalhes ponto a ponto das rotas, proteção/exclusão de clipes e atualização/limpeza remota da **Chave API Gemini**.

## Instalar no celular como aplicativo (PWA)

- **iPhone / iPad (Safari):** abra a URL da Vercel no Safari, toque em **Compartilhar** e selecione **Adicionar à Tela de Início**.
- **Android (Chrome):** abra a URL no Chrome, toque no **Menu (⋮)** e selecione **Instalar aplicativo** (ou **Adicionar à tela inicial**).

O Service Worker (`/sw.js`) faz cache do shell estático em produção para abertura rápida em tela cheia.
