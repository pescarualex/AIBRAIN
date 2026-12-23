# Routerul AIBRAIN în versiunea livrată

Document de utilizare și sinteză a verificărilor pentru sursele `9b28d2c`. Vezi și [raportul de livrare](AIBRAIN-FINAL-RELEASE.md).

## Alegerea modelului și verificarea execuției

Fiecare agent are propria sarcină în conversație. Aplicația păstrează obiectivul, preferințele și bugetul la reluarea sesiunii sau după repornire. De exemplu, „continuă cu Sol High” selectează explicit modelul și efortul. „Revino la modelul meu” restabilește configurația utilizatorului. O alternativă ambiguă lasă selecția anterioară în vigoare. O cerere incompatibilă cu furnizorul este refuzată cu explicație.

Comanda `/router status` arată modelul cerut, decizia routerului, lansarea și observația din sesiune. Selecția explicită are prioritate. Câmpul alegerii automate poate rămâne necompletat. Pentru `MATCH` sunt necesare dovezi ale turei curente. Lipsa dovezilor produce `UNVERIFIED`, iar o diferență confirmată produce `MISMATCH`. Consumul și costurile estimate trebuie interpretate pentru tura și modelul observate. O cotă necunoscută nu înseamnă consum zero.

## Continuare și oprire

Limitele implicite sunt trei continuări automate și 1.500.000 de tokeni contorizați pe sarcină. Se configurează cu `/router continuari=N` și `/router buget=N`. Pentru dezactivare se folosește `/router continuari=off`. La atingerea pragului de 95% din cota cunoscută, reluarea se oprește. După două ture fără progres, escaladarea respectă modelul ales explicit. O constatare nouă obținută prin citire poate fi progres.

O declarație terminală `AIBRAIN-STATUS` descrie activitatea rămasă. Exemplele citate nu dau instrucțiuni. Un proces activ rămâne deschis până la încheierea lui, inclusiv atunci când o altă activitate s-a terminat. Stop, o aprobare în așteptare, o contradicție sau o operație ambiguă opresc reluarea automată. O activitate locală recunoscută și independentă poate continua.

Pentru o operație externă contează instrucțiunea explicită a utilizatorului din sarcina curentă, cu aceeași țintă și în aceleași condiții. Un câmp `needs` gol nu acordă permisiuni. Permisiunile CLI, MCP și ale sistemului rămân obligatorii. Politica prudentă acceptată poate opri și formulări legitime pe care aplicația nu le poate clasifica.

## Izolare și limite verificate

Aplicația controlează reluările concurente în același director pe aceeași mașină. Identitatea procesului agentului este păstrată redundant pentru cazul în care procesul părinte se închide. Dacă ambele înregistrări sunt deteriorate, reluarea automată se oprește. Protecția urmărește procesul agentului. Ea nu garantează coordonarea între calculatoare, între versiuni incompatibile sau pentru comenzi desprinse de agent.

Verificările independente ale BUG-1429–1440 au acoperit selectarea și atribuirea modelului, autorizarea, interpretarea răspunsurilor, progresul și protecția directorului de lucru. La verificarea finală a BUG-1431, cele 174 de scenarii de oprire nu au produs continuări nejustificate. Din 60 de controale de continuare, 50 au continuat. Opririle prudente au fost acceptate de proprietar. Dovezile detaliate rămân în evidența de verificare a proiectului.
