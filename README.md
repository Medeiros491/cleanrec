# CleanRec 0.2.0 — projeto Android nativo

Gravador de tela em Kotlin nativo, sem Compose, AppCompat ou bibliotecas de UI externas.

## O que mudou nesta versão
- Captura de áudio interno com `AudioPlaybackCapture` (Android 10+).
- Codificação AAC-LC a 128 kbps e inclusão da faixa de áudio no MP4.
- Captura de microfone e modo combinado interno + microfone, com mistura PCM.
- Solicitação da permissão `RECORD_AUDIO` ao selecionar qualquer modo de áudio.
- Vídeo H.264 por encoder de hardware, usando Surface/VirtualDisplay sem copiar frames para a CPU.
- Salvamento em `Movies/CleanRec` via MediaStore.

## Limitações importantes
- **Áudio interno depende do aplicativo/jogo permitir captura.** O Android respeita a política de reprodução de cada app; alguns jogos podem bloquear a captura ou entregar silêncio. O CleanRec não consegue contornar esse bloqueio.
- O primeiro teste deve ser feito com outro app que permita captura de reprodução, para separar uma limitação do jogo de um problema no gravador.
- O modo combinado depende de o Android permitir a captura simultânea do microfone e da reprodução no aparelho.
- 60 FPS e 1080p são solicitações ao encoder, não garantias; desempenho depende do hardware, temperatura e carga do jogo.
- Esta entrega é o **projeto-fonte**, não um APK compilado. Não foi possível compilar/testar neste ambiente porque não há Android SDK nem Gradle instalados.

## Compilar
Abra a pasta `CleanRec` no Android Studio, com JDK 17 e Android SDK Platform 35 instalados. Use **Build > Build APK(s)**. O projeto usa Android Gradle Plugin 8.7.3 e Kotlin 2.0.21.

## Teste sugerido no Realme 14 5G
1. Compile e instale o APK.
2. Selecione 720p, 30 FPS, 8 Mbps e **Áudio interno**.
3. Conceda a permissão de gravação de áudio e a permissão de captura de tela.
4. Faça uma gravação curta em um app/jogo que permita captura de áudio.
5. Pare pela notificação e confira o MP4 em `Movies/CleanRec`.
6. Se houver vídeo, mas não som apenas em um jogo específico, esse jogo pode estar bloqueando a captura interna.


## Correção 0.2.1 — duração do MP4

A faixa de vídeo agora normaliza os timestamps do encoder tomando o primeiro frame gravado como tempo zero. Alguns dispositivos/encoders fornecem timestamps baseados no tempo desde a inicialização do aparelho; gravá-los diretamente no MP4 pode fazer um clipe curto aparecer com duração de muitas horas. A alteração corrige essa origem provável da duração incorreta.

Esta correção ainda precisa ser compilada e testada no aparelho.


### 0.2.2 — correção de compilação

Declaradas e reinicializadas as variáveis usadas para normalizar os timestamps de vídeo (`firstVideoPtsUs` e `lastVideoPtsUs`). Esta alteração corrige as referências não resolvidas reportadas pelo Kotlin Compiler no GitHub Actions. A compilação ainda precisa ser executada no workflow para confirmação.
