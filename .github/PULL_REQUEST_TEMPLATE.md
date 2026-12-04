## Özet
- Ne değişti ve neden?

## Doğrulama
- [ ] `./gradlew testDebugUnitTest`
- [ ] `./gradlew detekt lintDebug`
- [ ] `python3 -m unittest discover -s scripts -p "test_*.py" -v`
- [ ] Cihazda manuel doğrulama (UI/overlay değişikliği varsa)

## Kontrol Listesi
- [ ] Klasör == Kotlin paketi kuralına uyuldu
- [ ] Sürümler yalnızca `gradle/libs.versions.toml` içinde
- [ ] Kodda/betiklerde gizli anahtar veya parola yok
