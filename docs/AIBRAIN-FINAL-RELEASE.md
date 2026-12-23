# AIBRAIN — Livrarea finală din 23 decembrie 2026

**Instalarea în producție a fost verificată pe Fedora 45. Funcționalitățile sunt înghețate.** Versiunea instalată provine din candidatul aprobat `9b28d2c526f0981b743d895cb7aa6301860593c9`. Pachetul păstrează numărul de versiune existent. Semnătura și amprentele fișierelor identifică instalarea livrată.

| Activitate | Rezultat | Dovezi |
|---|---|---|
| Inventar și integrare | Reușit | 18 ramuri și 9 directoare de lucru. Avansare directă cu 45 de commituri pe main. |
| Remedieri | Incluse | BUG-1429–1440 prin router-remediation, apoi BUG-1556–1558 prin web-stabilization. |
| Maven și Java | Reușit | Core compilat și împachetat, fără teste proprii. Chat 1.367/1.367 și Desktop 18/18. Nicio eroare sau omisiune. |
| Python | Reușit | Chat 39/39, Web 32/32, adversariale 13/13, compatibilitate pe copii 3/3. |
| Împachetare | Reușit | JDK 17, jpackage, scriptul oficial desktop/package.sh --no-build după compilare. 245 de intrări în /opt/aibrain. |
| Semnare | Verificată | Semnătura OpenPGP V4 RSA/SHA512, antetul și conținutul au trecut verificarea rpmkeys. |
| GitHub | Surse confirmate | main pe pescarualex/AIBRAIN la `fc28525bde781d7365e73025c75bffba51d01447` înainte de documentație. Confirmarea finală se păstrează lângă RPM și în TASK-1559. |
| Backup și revenire | Verificate | 420 de fișiere validate, bază deschisă și migrată în copie izolată, vechiul RPM și configurațiile păstrate. |
| Reinstalare | Reușită | Simulare RPM, reinstalarea unui singur pachet, rpm -V fără abateri. Fișierul JAR instalat este identic cu cel construit. |
| Migrare | Reușită | Schema 13 → 14. Integritate SQLite validă, zero încălcări de chei externe și valori păstrate în 23 de tabele. |
| Desktop și Web | Reușit în limitele indicate mai jos | Fereastră vizibilă, închidere normală, serviciu repornit, controale de acces active, Stop și ordonare 2/2. |
| Furnizori autentificați | 4/4 MATCH | Două lansări Claude Code și două Codex, inclusiv câte o oprire pentru aprobare. |
| DevTrack | Remedieri rezolvate | TASK-1441, TASK-1487, TASK-1525, TASK-1526 și cele 15 defecte au starea Resolved. Dosarul livrării este TASK-1559. |

## Proveniență și limitele integrării

La inventar, main local și cel de pe GitHub coincideau la `7334773dfbc3db5b34ed8ac46683539fabea6274`. Intervalul integrat este `7334773..9b28d2c`. Etapele routerului au fost `53d11ba`, `6e479b8`, `6e71bda`, `025304b` și `b8a1883`. Ultimele trei corecții sunt `b2a516d` pentru BUG-1556, `d9d2e91` pentru BUG-1557 și `9b28d2c` pentru BUG-1558. Arborele Git de producție este `fa40f9a06b5d143063eb7467642701c23faf8890`. Commitul `fc28525` actualizează exclusiv excluderile locale din .gitignore.

Au fost verificate ramurile main, phone-composer, router-adaptive, router-budget, router-poc, router-remediation, router-ui, router-virtual-lab, web-stabilization și ramurile cu prefixul worktree- pentru auto-index, check-colors, codex-router-model, journal-plans, resilience-and-backlog, review-fixes, router-analysis, router-auto și router-default.

Directoarele verificate sunt rădăcina și cele din `.claude/worktrees/` pentru auto-index, check-colors, codex-router-model, journal-plans, resilience-and-backlog, router-analysis, router-auto și router-default. Directorul blocat router-analysis conține ramura router-remediation, deja inclusă integral în web-stabilization. Toate directoarele au fost păstrate.

Singurul commit divergent, `4cdd8cd` din worktree-router-analysis, cuprinde o analiză istorică și date brute. A rămas local, împreună cu arhivele de verificare, probele istorice, notele de proiectare și fișierele IDE. Copia regenerată a memory.jar avea același conținut intern și a fost salvată separat. [Sinteza routerului](AIBRAIN-ROUTER.md) consemnează comportamentul acceptat fără a publica datele de test private.

Documentația este într-un commit separat. SHA-ul acestuia se obține cu `git log -1 --format=%H -- docs/AIBRAIN-FINAL-RELEASE.md`. Valoarea citită de pe GitHub prin `git ls-remote origin refs/heads/main` la livrare este consemnată în `desktop/target/dist/PROVENIENTA-9b28d2c.txt` și în TASK-1559. Nicio altă ramură sau versiune publică GitHub nu face parte din livrare.

## Pachet și protecția instalării

Compilarea a folosit un export al surselor aprobate și un director temporar verificat în afara Git, sub /var/tmp. Markerul /tmp/.git a rămas intact. Cele 2.122 de intrări ale arhivelor Chat comparate au fost identice. Verificarea pachetului a inclus zece clase Chat și router. Nu s-au inclus profiluri, credențiale sau baze de test.

| Element | Valoare |
|---|---|
| RPM semnat | `desktop/target/dist/aibrain-0.1.4-1.x86_64.rpm` · 105.128.715 octeți |
| SHA-256 RPM | `82ecca51afaf8f4fc57c611fea11353b7d54d3992d195c414a63f01eaebdb648` |
| Amprenta publică a cheii existente aprobate | `8698CC8DBB5ACDC81EB7C77EC0B7879EB24EEB21` |
| SHA-256 antet instalat | `f728e334085b2009a2176eaa2002947de20587b7b5dc9a902bcdbb1868d4fc4e` |
| SHA-256 /opt/aibrain/lib/app/aibrain-desktop.jar | `b1a231df5a36fcd056aa3d19a4a0d437d35d2f3d9549dbf41232dce0b4db9382` |
| SHA-256 chat/target/aibrain-chat.jar | `be34a87fa73a1cd511ba932d9fc0d2278b50c5242270cdf51d1ec7a88da8876d` |

Backupul privat se află în `~/.local/state/aibrain/backups/20261223-091352-9b28d2c/`, cu acces limitat proprietarului. Copia bazei `~/.aibrain/memory.db` a folosit API-ul SQLite de backup compatibil cu WAL. SHA-256 al copiei este `49711465132f769502d68ef661a5b6d6830df7f21cc1d7f6aec9247d198872b9`, iar cel al manifestului este `173aa90d2d09de294168bd9dfc58e37bcbcaa00715aeb88992e5682e0ce26358`. Backupul acoperă configurațiile, resursele persistente și fișierele necesare revenirii. Directoarele de proiect independente și înregistrările tranzitorii de blocare au rămas la locațiile lor.

Vechiul RPM, nesemnat, cu același număr de versiune, a fost identificat prin antet și JAR și păstrat sub `revenire/`. Pentru revenire se opresc controlat componentele, se conservă separat starea nouă și se restaurează împreună pachetul anterior verificat și o copie a profilului de schemă 13, respectând politica de semnare. Revenirea efectivă nu a fost necesară.

Simularea DNF indica invalidarea unei tranzacții pregătite pentru 177 de actualizări de sistem. S-a utilizat `rpm --test --reinstall`, urmat de `rpm --reinstall` cu autorizare pe host. Amprentele tranzacției de sistem au rămas identice. La prima oprire, serviciul a raportat codul 143 la SIGTERM. Înainte de reinstalare s-au confirmat absența activităților și oprirea efectivă cu MainPID zero. Sesiunile independente au rămas intacte.

## Date și verificări după reinstalare

Migrarea s-a făcut exclusiv cu `ChatMain --migrate` din JAR-ul instalat. Comparația la nivel de rând și coloană a confirmat păstrarea datelor anterioare inclusiv după probe. Inventarul cuprinde 5 conversații, 1 topic, 1.855 de mesaje Chat, 417 sesiuni de memorie, 79.753 de mesaje de memorie, 6 referințe de sesiune în 8 stări de agent, 3 configurații router, 8 înregistrări de consum, 652 de măsurători, 595 de decizii și 1.452 de intrări în jurnal. Preferințele și configurația serviciului au fost păstrate.

Aplicația instalată a deschis o fereastră de 1.600 × 1.000 și s-a închis cu codul zero pe un profil izolat. Clasele instalate au citit toate cele cinci conversații dintr-o copie migrată. Serviciul aibrain-phone.service a revenit activ, cu pornire automată și zero reporniri neprevăzute. Accesul local fără identitate a primit 403, iar HTTPS fără asociere a primit 401. Verificarea funcțională autentificată pentru Stop și ordonare a folosit un mediu local izolat cu furnizori simulați. Nu s-a efectuat o asociere interactivă de telefon. Nu s-au observat erori critice după repornire.

| Furnizor | Cerut și lansat | Observat în sesiune | Rezultat |
|---|---|---|---|
| Claude Code | sonnet, low | claude-sonnet-5-6, low | 2 MATCH, o oprire AWAITING_APPROVAL și o activitate locală PARTIAL |
| Codex | gpt-6.2-sol, low | gpt-6.2-sol, low | 2 MATCH, o oprire AWAITING_APPROVAL și o activitate locală PARTIAL |

Selecția a fost explicită, fără o alegere automată separată. Toate cele patru răspunsuri sintetice au fost primite și salvate. Prima verificare a presupus greșit că mesajul inițial are numărul 1. Mesajul real avea numărul 3. Verificarea prin identificatori, autor și conversație a confirmat legăturile, preferințele și rezultatele după repornire, fără lansări suplimentare. Comanda `/router status` a reflectat dovezile turei. Nicio operație externă nu a fost inițiată. Pentru ambele activități locale decizia de continuare a fost confirmată separat, fără o nouă lansare reală. Bugetul a fost utilizat integral.

## Decizia de livrare

Nu a rămas un blocaj tehnic demonstrat. După verificarea livrării se admit doar remedieri ale defectelor confirmate, corecții de securitate, remedieri ale pierderilor de date și ale problemelor operaționale importante. Orice funcționalitate nouă necesită aprobarea explicită a lui Alex. Această decizie este înregistrată în TASK-1559.
