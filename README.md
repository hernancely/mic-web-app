# Mic OBS

Usa el micrófono del celular Android como micrófono inalámbrico para OBS (y tu transmisión de YouTube).

## Compilar
- **Android Studio:** File → Open → carpeta `MicOBS` → Build → Build APK(s). La APK queda en `app/build/outputs/apk/`.
- **GitHub Actions:** sube la carpeta a un repo; el workflow `Compilar APK` genera la APK en la pestaña Actions → Artifacts.

## Usar
1. Celular y PC en la misma red WiFi.
2. Abre Mic OBS → INICIAR MICRÓFONO. Copia la URL que muestra (ej. `http://192.168.1.50:8080/mic.wav`).
3. En OBS: Fuentes → + → **Fuente multimedia** → desmarca "Archivo local" → en "Entrada" pega la URL.
   Deja vacío "Formato de entrada", pon "Almacenamiento en búfer de red" en 0 MB y marca
   "Reiniciar la reproducción cuando la fuente se active".
4. En el Mezclador de audio de OBS verás la nueva fuente; esa es la que sale a YouTube.
5. Si OBS no reproduce tu voz en los audífonos, ve a Propiedades de audio avanzadas y pon "Monitorear y emitir" solo si lo necesitas.

Prueba rápida: abre `http://IP_DEL_CELULAR:8080/` en el navegador del PC.
Si el PC no conecta, permite el puerto 8080 o revisa que la red WiFi no tenga "aislamiento de clientes".
