# Guia de Instalação do Efira no Netgear Nighthawk M1 (MR1100) via Telnet

Este tutorial explica passo a passo como instalar e executar o daemon `efira-diagd` no **Netgear Nighthawk M1 (MR1100)** usando apenas acesso **Telnet**, e como conectar o aplicativo **Efira** a ele.

---

## Visão Geral do Hardware

| Componente | Detalhes |
| :--- | :--- |
| **Modem / SoC** | Qualcomm `MDM9650` (Snapdragon X16 LTE) |
| **Arquitetura da CPU** | ARM 32 bits (`armv7l`), Linux kernel `3.18.x` |
| **Binário necessário** | `efira-diagd-linux-armv7` (estático, sem dependências externas) |
| **Transporte DIAG** | `/dev/diag` (modo *memory-device* automático) |
| **Transporte QMI** | `AF_MSM_IPC` (IPC Router legado, embutido no `efira-diagd`) |
| **Pasta persistente** | `/data/` (mantém o binário mesmo após reiniciar o modem) |
| **Porta padrão** | TCP `43555` |

Com o `efira-diagd` rodando no MR1100, o Efira recebe dados completos via rede (Wi-Fi/LAN): **Live Data**, **Mapa**, **Info** (DMS, SIM, IMS, CA, MBN, EFS e NV) e **Forcing** (seleção de RAT, bandas e bloqueios via QMI).

---

## Pré-requisitos

1. **Acesso root via Telnet já habilitado no MR1100** (como ativar o Telnet varia conforme a versão do firmware do MR1100; este guia assume que `telnet <ip-do-mr1100>` já abre o shell `root`).
2. Um computador (Windows, Linux ou macOS) conectado ao MR1100 (por USB ou Wi-Fi/Ethernet).
3. Um cliente **Telnet** no PC:
   - **Windows:** [PuTTY](https://www.putty.org/) (modo *Telnet*, porta `23`) ou o cliente Telnet nativo do Windows (*Ativar ou desativar recursos do Windows* → marque **Cliente Telnet**).
   - **Linux / macOS:** `telnet` via terminal (ou `nc <ip-do-mr1100> 23`).

> **Nota:** Nos comandos abaixo, substitua `<ip-do-mr1100>` pelo IP do seu MR1100 (por padrão `192.168.1.1`, ou o IP configurado na sua LAN, como `192.168.40.1`) e `<ip-do-seu-pc>` pelo IP que o seu computador recebeu do MR1100.

---

## Passo 1: Baixar (ou Compilar) o Binário `armv7`

O MR1100 usa processador **ARM 32 bits (`armv7l`)**, portanto você precisa do arquivo **`efira-diagd-linux-armv7`** (não use o `arm64`).

### Opção A — Baixar o binário pronto (Recomendado)

1. Acesse a página de [Releases do Efira no GitHub](https://github.com/amorim/efira/releases/latest).
2. Baixe o arquivo **`efira-diagd-linux-armv7`** (e opcionalmente o `efira-diagd-linux-armv7.sha256` para conferir o hash).

### Opção B — Compilar a partir do código-fonte (Linux ou WSL)

Se preferir compilar manualmente no Ubuntu/Debian ou WSL:

```bash
sudo apt-get update && sudo apt-get install -y gcc-arm-linux-gnueabi libc6-dev-armel-cross
./android/modemd/build-remote.sh
```

O binário estático será gerado em:
```text
android/modemd/out/efira-diagd-linux-armv7
```

---

## Passo 2: Conectar ao MR1100 por Telnet

Abra o terminal (ou PuTTY) no seu PC e conecte-se ao MR1100:

```bash
telnet <ip-do-mr1100>
```

Você cairá diretamente no shell `root` (`#`). Confirme a arquitetura e que `/data` está gravável:

```sh
uname -a
df -h /data
```

A saída de `uname -a` deve mostrar `armv7l` (ex.: `Linux mdm9650 3.18.44 ... armv7l`) e `/data` deve ter pelo menos ~`1,5 MB` livres.

---

## Passo 3: Transferir o `efira-diagd` para o MR1100 (usando Telnet)

Como o MR1100 normalmente não tem servidor SSH/SCP via Telnet, a forma mais simples de enviar o binário é abrir um servidor HTTP temporário no seu PC e baixar pelo próprio MR1100.

### Método A — Servidor HTTP local no PC + `wget` no MR1100 (Mais fácil)

1. **No seu PC**, descubra seu IP na rede do MR1100:
   - **Windows (PowerShell/CMD):** `ipconfig` (procure o IPv4 na mesma faixa do MR1100, ex.: `192.168.1.100`).
   - **Linux / macOS:** `ip addr` ou `ifconfig`.

2. **No seu PC**, abra um terminal na pasta onde está o arquivo `efira-diagd-linux-armv7` e inicie um servidor HTTP temporário na porta `8080`:
   ```bash
   python -m http.server 8080
   ```
   *(No Linux/macOS use `python3 -m http.server 8080`. Se o Firewall do Windows exibir um aviso, clique em **Permitir acesso** na rede privada.)*

3. **Na sessão Telnet do MR1100**, baixe o binário para `/data/efira-diagd` e dê permissão de execução:
   ```sh
   wget -O /data/efira-diagd http://<ip-do-seu-pc>:8080/efira-diagd-linux-armv7
   chmod +x /data/efira-diagd
   ```
   *(Se o seu firmware não tiver `wget`, tente com `curl`:)*
   ```sh
   curl -o /data/efira-diagd http://<ip-do-seu-pc>:8080/efira-diagd-linux-armv7
   chmod +x /data/efira-diagd
   ```

4. Assim que o download terminar, pressione `Ctrl+C` no terminal do Python no PC para fechar o servidor HTTP.

5. Confira o tamanho do arquivo no MR1100 (deve ter cerca de `930 KB`–`1 MB`, e não `0` bytes):
   ```sh
   ls -lh /data/efira-diagd
   ```

### Método B — Transferência via `nc` (Netcat), caso não tenha `wget` nem `curl`

1. **Na sessão Telnet do MR1100**, deixe o `nc` aguardando o arquivo na porta `9999`:
   ```sh
   nc -l -p 9999 > /data/efira-diagd
   ```
2. **No PC (Linux / macOS / WSL)**, envie o binário:
   ```bash
   nc <ip-do-mr1100> 9999 < efira-diagd-linux-armv7
   ```
3. Quando terminar (pressione `Ctrl+C` se o `nc` não fechar sozinho após alguns segundos), volte ao Telnet do MR1100 e marque como executável:
   ```sh
   chmod +x /data/efira-diagd
   ls -lh /data/efira-diagd
   ```

### Método C — Via `adb push` (se o MR1100 estiver no USB com ADB habilitado)

```bash
adb push efira-diagd-linux-armv7 /data/efira-diagd
adb shell chmod +x /data/efira-diagd
```

---

## Passo 4: Testar e Iniciar o `efira-diagd` no MR1100

### 1. Teste rápido em primeiro plano

Na sessão Telnet do MR1100, execute:

```sh
/data/efira-diagd -tcp 43555
```

Você deve ver uma saída parecida com:

```text
efira-diagd efira-147 listening on TCP 43555 (QMI: on)
libdiag.so disabled in standalone build
```

- **`(QMI: on)`** confirma que o suporte QMI embutido (`AF_MSM_IPC`) inicializou corretamente.
- Pressione `Ctrl+C` para encerrar o teste (o encerramento limpo devolve `/dev/diag` ao modo USB automaticamente).

### 2. Iniciar em segundo plano (continua rodando após fechar o Telnet)

Para manter o daemon rodando mesmo depois de encerrar a janela do Telnet:

```sh
nohup /data/efira-diagd -tcp 43555 >/dev/null 2>&1 &
```

> **Dica de segurança (recomendado):** para garantir que o `efira-diagd` escute **apenas** na interface LAN/Wi-Fi do MR1100 (e nunca na interface celular/WAN), informe o IP local antes da porta:
> ```sh
> nohup /data/efira-diagd -tcp <ip-do-mr1100>:43555 >/dev/null 2>&1 &
> ```

Confirme que o processo está ativo e escutando na porta `43555`:

```sh
ps | grep efira-diagd
netstat -tlnp 2>/dev/null | grep 43555
```

---

## Passo 5: Verificar a Conexão a partir do PC (Opcional)

Em um terminal no PC, envie um comando `version` para confirmar que o MR1100 responde pela rede:

**Linux / macOS / WSL:**
```bash
printf '{"cmd":"version"}\n' | nc <ip-do-mr1100> 43555
```

**Windows (PowerShell):**
```powershell
python -c "import socket; s=socket.create_connection(('<ip-do-mr1100>',43555),5); s.sendall(b'{\"cmd\":\"version\"}\n'); print(s.recv(4096).decode()); s.close()"
```

Resposta esperada:
```json
{"ok":true,"version":"efira-147","qmi":true,"host":"mdm9650","kernel":"3.18.44 armv7l","hardware":"Qualcomm Technologies, Inc MDM9650"}
```

Se a conexão der tempo esgotado (*timeout*), verifique se o firewall (`iptables`) do MR1100 está bloqueando a porta `43555` na LAN e, se necessário, libere-a no Telnet:

```sh
iptables -I INPUT -p tcp --dport 43555 -j ACCEPT
```

---

## Passo 6: Adicionar o MR1100 no Aplicativo Efira

1. Conecte o seu celular Android ao Wi-Fi (ou à mesma rede LAN) do MR1100.
2. Abra o **Efira** → **Settings (Configurações)** → **Remote Modems (Modems Remotos)** → toque em **Add (Adicionar)**.
3. Preencha os campos:
   - **Name (Nome):** `Nighthawk M1` (ou qualquer nome que desejar — ele será exibido na barra superior do app).
   - **Type (Tipo):** **Qualcomm**
   - **Host / IP:** `<ip-do-mr1100>` (ex.: `192.168.1.1` ou `192.168.40.1`)
   - **Port (Porta):** `43555`
4. Toque em **Save (Salvar)** e selecione o dispositivo na lista (ou alterne a qualquer momento pelo seletor de dispositivo no topo das telas **Live Data**, **Map**, **Info** e **Forcing**).
5. Para voltar ao modem interno do celular, toque no seletor no topo e escolha **This phone**.

---

## Uso Diário, Reinicialização e Gerenciamento

### Após reiniciar o MR1100

O arquivo `/data/efira-diagd` permanece salvo após reinicializações, mas o processo precisa ser iniciado novamente (a menos que você configure um script de inicialização no firmware). Basta abrir o Telnet e rodar:

```sh
nohup /data/efira-diagd -tcp 43555 >/dev/null 2>&1 &
```

*(Caso o seu firmware tenha um script de inicialização gravável — por exemplo em `/etc/init.d/` ou `/etc/rc.local` — você pode adicionar essa linha nele para subir automaticamente no boot. Evite modificar arquivos em partições somente leitura sem antes fazer backup.)*

### Parar o `efira-diagd` com segurança

Sempre use `kill` (sinal `SIGTERM`) — **nunca `kill -9`** — para que o daemon limpe as máscaras DIAG e devolva `/dev/diag` ao modo USB:

```sh
kill $(pidof efira-diagd)
```

*(Se o `pidof` não existir no seu firmware, veja o PID com `ps | grep efira-diagd` e rode `kill <PID>`.)*

### Atualizar o binário

```sh
kill $(pidof efira-diagd)
# transfira o novo efira-diagd-linux-armv7 para /data/efira-diagd e rode chmod +x /data/efira-diagd
nohup /data/efira-diagd -tcp 43555 >/dev/null 2>&1 &
```

### Desinstalar

```sh
kill $(pidof efira-diagd)
rm -f /data/efira-diagd
```

---

## Solução de Problemas

- **`wget` não consegue baixar do PC (`Connection timed out` ou `Connection refused`):**
  - Confirme que o servidor `python -m http.server 8080` ainda está rodando.
  - Verifique se o Firewall do Windows não está bloqueando a porta `8080` na rede atual.
  - Confirme que o IP usado no `wget` é o IP do PC na mesma sub-rede do MR1100.
- **O Efira fica em "Offline" ou dá timeout ao conectar:**
  - Verifique se o celular está conectado ao Wi-Fi/LAN do MR1100 e se o IP e a porta (`43555`) estão corretos.
  - No Telnet do MR1100, confira se o processo está rodando (`ps | grep efira-diagd`) e se não há regra de `iptables` bloqueando a porta `43555`.
- **`cannot listen on TCP 43555: Address already in use`:**
  - Já existe uma instância do `efira-diagd` rodando. Encerre-a com `kill $(pidof efira-diagd)` antes de iniciar outra.
- **Conectou, mas não aparecem dados ao vivo de LTE / sinalização (L3):**
  - Outro programa (como QPST/QXDM no cabo USB ou um logger interno do modem) pode estar segurando a sessão de `/dev/diag`. Desconecte ferramentas DIAG no USB e reinicie o `efira-diagd`.
- **A porta DIAG USB (QPST/QXDM) parou de responder no PC:**
  - Enquanto o `efira-diagd` está rodando, ele coloca `/dev/diag` em modo *memory-device*. Ao parar o daemon corretamente com `kill $(pidof efira-diagd)`, o modo USB é restaurado automaticamente. Se o processo foi morto com `kill -9`, basta iniciar e parar o `efira-diagd` normalmente (ou reiniciar o MR1100).
- **`QMI: unavailable` ao iniciar:**
  - Confirme que você está usando o binário oficial `efira-diagd-linux-armv7` (compilado com `./build-remote.sh`, que ativa QMI embutido) e que ele está sendo executado como `root`.
