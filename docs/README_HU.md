[English](README.md) | **Magyar**

<p align="center">
  <img src="images/icon.png" width="128" height="128" alt="QourieR ikon">
</p>

<h1 align="center">QourieR</h1>

<p align="center">
  <strong>Fájlok átvitele egyik Android telefonról a másikra - kizárólag a képernyő és a kamera használatával.</strong>
</p>

### Sebesség-beállítások

| Beállítás | QR-kód | Bájt/kód | Kódok | Váltakozás | Max. sebesség (60 Hz-es kijelző) | Max. sebesség (120 Hz-es kijelző) |
| --- | --- | --- | --- | --- | --- | --- |
| Biztonságos | V20-M | 652 | 1 | ≤ 15/mp | ~9,5 KB/mp | ~9,5 KB/mp |
| Kiegyensúlyozott | V27-L | 1451 | 2 | ≤ 30/mp (egyenként) | ~85 KB/mp | ~85 KB/mp |
| Turbó | V40-L | 2939 | 2 | ≤ 60/mp (egyenként) | ~172 KB/mp | ~344 KB/mp |

A maximális sebességek elméleti maximumok, a valódi sebesség a környezettől, az eszközök kamerájától és képernyőjétől is függ.
A fájlméret maximum 32MB lehet.

## Képernyőképek

<p align="center">
  <img src="images/screenshot_1.png" width="250" alt="Főmenü"> &nbsp;&nbsp;&nbsp;&nbsp;
  <img src="images/screenshot_2.png" width="250" alt="Fájl küldése">
</p>

## Használat

**Küldő:** *Fájl küldése* → fájl kiválasztása → sebesség beállítása → *Sugárzás indítása*. A
képernyő megtelik QR-kódokkal; a *Részletek megjelenítése* opcióval élő statisztikák (frissítési gyakoriság, kódok száma másodpercenként) is láthatóvá válnak.
Fájlokat bármely más alkalmazásból is megoszthat a QourieR-rel.

**Fogadó:** *Fájl fogadása* → kamera-hozzáférés engedélyezése → a másik telefonra irányítás →
az előnézetben lévő kódokra koppintás a fókusz rögzítéséhez. Az előnézet alatti statisztikák
tájékoztatnak a folyamat aktuális állapotáról: kamerafelbontás és képkockasebesség (fps),
másodpercenkénti dekódolások száma és azok költsége, valamint az egy képkockában talált kódok száma. A folyamat végén a fájl ellenőrzőösszeg (checksum) alapján hitelesítésre kerül, majd mentődik:

- Android 10+ → `Downloads/QourieR/`
- Android 7-9 → az alkalmazás saját külső könyvtára, amely a *Megosztás* (Share) gombon keresztül érhető el

### Az optimális átviteli sebesség elérése

- Támassza ki mindkét telefont egymástól 10-15 cm távolságra úgy, hogy a kódok kitöltsék a kamerakép nagy részét. A kéz remeghet, de egy bögrének támasztott telefon stabil marad.
- Miután a telefonokat elhelyezte, koppintson a kódokra a fogadó eszköz előnézeti képén a fókusz rögzítéséhez.
- Ügyeljen arra, hogy ne tükröződjön fény a küldő eszköz képernyőjén; a rendszer automatikusan maximális fényerőre állítja azt.
- Ha a kódok túl kicsinek tűnnek az előnézetben, vagy a „kódok képkockánként” (Codes per frame) érték a képernyőn jelzett szám alatt marad, állítsa a fogadó eszközt **Részletes** (Detail) módba, mielőtt alkalmazná az előbeállítást.

## Támogatott nyelvek
* Angol
* Magyar

Fordításokat szívesen fogadunk.