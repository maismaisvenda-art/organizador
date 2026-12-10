# Organizador — app para Android

Organizador de arquivos com:

- **Pastas dentro de pastas**, sem limite de níveis
- **Pastas com senha**: o conteúdo é criptografado (AES-256). Sem a senha, ninguém abre
- **Bloqueio automático** quando você sai do app por mais de 2 minutos
- **Editor de texto completo**: negrito, itálico, sublinhado, tachado, títulos, fontes, tamanhos, cores, marca-texto, listas, lista de tarefas, alinhamento, recuo, links, imagens, tabelas, localizar e substituir, contagem de palavras e salvamento automático
- **WhatsApp**: notas e arquivos vão direto para o WhatsApp, já anexados
- **Pastas do celular**: abre Downloads, Documentos, WhatsApp, Câmera, Imagens e todo o armazenamento interno. Dá para importar um arquivo ou uma pasta inteira, abrir com outro app ou enviar
- **Organização inteligente**: arquivos importados vão sozinhos para Imagens, PDFs, Documentos, Planilhas, Vídeos, Áudios…
- Busca em tudo, grade ou lista, ordenar, mover, renomear, backup e restauração
- Exportações vão para **Download/Organizador**

Funciona no Android 8 ou mais novo.

---

## Como gerar o APK (sem instalar nada no computador)

1. Crie uma conta grátis em **github.com** (pode ser pelo celular).
2. Toque em **+ › New repository**, dê o nome `organizador` e crie.
3. Toque em **uploading an existing file** e envie **todos os arquivos e pastas** deste projeto (descompacte o .zip antes). Confirme em **Commit changes**.
   - A pasta `.github` precisa ir junto. Se o navegador do celular não deixar enviar pastas, use um computador nesse passo.
4. Abra a aba **Actions**. A tarefa **Gerar APK** começa sozinha e leva uns 5 minutos.
5. Quando ficar verde, abra a página do repositório › **Releases** › baixe **Organizador.apk** pelo celular.

## Como instalar no celular

1. Toque no arquivo **Organizador.apk** baixado.
2. Se o Android avisar, toque em **Configurações** e permita **instalar apps desta fonte**.
3. Toque em **Instalar**. O Google Play Protect pode avisar que o app é desconhecido (ele não veio da Play Store): toque em **Instalar mesmo assim**.

## Primeira vez no app

- Toque em **Novo › Abrir pastas do celular** e depois em **Permitir acesso**. Na tela do Android, ative **Permitir acesso para gerenciar todos os arquivos** para o Organizador e volte.
- A pasta **Cofre** é um exemplo de pasta com senha. A senha dela é **1234**. Troque em **⋯ › Alterar senha** ou apague a pasta.

## Onde ficam os dados

Tudo fica guardado **só no seu celular**, dentro do app. Se desinstalar o app, os dados são apagados. Use **Menu › Fazer backup** de vez em quando: o backup vai para Download/Organizador.

## Para quem usa Android Studio

Abra esta pasta no Android Studio e toque em **Run**. A interface fica em `app/src/main/assets/index.html` e a parte nativa em `app/src/main/java/br/com/organizador/MainActivity.kt`.
