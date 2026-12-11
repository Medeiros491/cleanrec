# CleanRec — primeira etapa

Projeto Android nativo em Kotlin, sem Compose, AppCompat ou bibliotecas de UI externas.

## Estado desta entrega
- Tela de configuração e fluxo de permissão MediaProjection.
- Serviço foreground com notificação e ação Parar.
- Captura de vídeo H.264 usando Surface do MediaCodec e VirtualDisplay.
- Salvamento via MediaStore em `Movies/CleanRec`.
- Opções de resolução, FPS, bitrate e quatro modos de áudio na interface.

**Limitação importante:** nesta primeira etapa, a captura de áudio ainda não está implementada. As quatro opções aparecem na interface, mas a gravação gerada é somente vídeo. A etapa seguinte implementará áudio interno/microfone e mixagem, além de reforçar o encerramento e sincronização do muxer.

## Abrir e compilar
Abra a pasta `CleanRec` no Android Studio. Use JDK 17 e instale Android SDK Platform 35. O projeto usa Android Gradle Plugin 8.7.3 e Kotlin 2.0.21. Gere o APK por Build > Build APK(s).

## Teste no Realme 14 5G
1. Instale o APK debug.
2. Abra CleanRec e escolha 720p / 30 FPS / 8 Mbps para o primeiro teste.
3. Toque em Iniciar gravação e autorize a captura de tela.
4. Faça uma gravação curta, depois pare pela notificação ou pelo botão.
5. Verifique `Movies/CleanRec`.

60 FPS é uma solicitação ao encoder, não uma garantia de captura efetiva. O desempenho depende do hardware, da carga do jogo e da temperatura.
