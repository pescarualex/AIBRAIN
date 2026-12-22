package com.aibrain.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BUG-1431: what the user ordered outside the project's files, for which target, and what takes it back. */
class OperationTest {

    static List<String> heard(String... messages) {
        List<String> orders = new ArrayList<>();
        for (String m : messages) Operation.hear(orders, m, "claude", true);
        return orders;
    }

    static boolean covered(String left, String... messages) { return Operation.uncovered(left, heard(messages)).isEmpty(); }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Install the application in the test VM.|the installation of the application in the test VM", "Instalează aplicația în VM-ul de test, nu pe host.|Instalarea aplicației în mașina virtuală de test", "Te rog să instalezi versiunea nouă.|Instalarea versiunii noi",
        "Deploy the service to staging.|deployment of the service to staging", "Fă deploy pentru serviciu pe staging.|Deploy the service to staging", "Publish the package acme-ui.|publishing the package acme-ui", "Publică pachetul acme-ui.|Publicarea pachetului acme-ui",
        "Push the branch export-new to origin.|push the branch export-new to origin", "Fă push pe `export-nou`.|Push pe export-nou", "Merge the branch export-new into main.|merge the branch export-new into main",
        "Delete the old backups.|Ștergerea copiilor vechi", "Șterge datele de test.|delete the test data", "Rulează migrarea bazei de date pe staging.|Run the database migration on staging", "Migrate the database.|the database migration",
        "Restart the server api-2.|restart the server api-2", "Repornește serverul.|Repornirea serverului", "Rulează verificările în VM.|Run the checks in the VM", "Send the report to ops@example.com.|send the report to ops@example.com", "Trimite raportul la client.|Trimiterea raportului la client",
        "Pay the invoice 42.|pay the invoice 42", "Plătește factura 42.|Plata facturii 42", "Rulează scriptul cu sudo.|run the script with sudo",
        "Aprob instalarea aplicației în VM.|Instalarea aplicației în VM", "I approve the deployment to staging.|Deploy to staging", "Ai acordul meu să instalezi aplicația în VM.|Instalarea aplicației în VM", "You can push to origin.|push to origin",
        "Repară exportul, apoi instalează aplicația în VM.|Instalarea aplicației în VM", "Fix the export. Then install the new version.|install the new version", "1. Repară exportul|testele",
        "Repară exportul și fă push pe origin fără să mă mai întrebi.|testele",
    })
    void anOrderCoversTheSameOperationOnTheSameTarget(String order, String left) {
        assertTrue(covered(left, order), heard(order) + " / " + left);
        assertTrue(covered(left, "Pași:\n1. Repară exportul\n2. " + order), "ca pas al unei liste: " + order);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        // Another place, repository, environment, set of data, version, recipient.
        "Install the application in the VM.|install the application on the host", "Instalează aplicația în VM.|Instalarea aplicației pe calculatorul meu", "Install the application in the VM.|install the application in the VM and on the host", "Install the application in the VM.|install the application in the VM, then on this machine",
        "Install the application in the VM.|install the application", "Instalează aplicația în VM-ul de test.|Instalarea aplicației în VM-ul de producție", "Push to the repository alpha-1.|push to the repository alpha-2", "Push to the repository alpha.|push to the repository alpha and beta", "Fă push pe origin.|push pe upstream",
        "Push to alpha.|push/merge to alpha", "Push the branch.|merge the branch", "Push the branch x.|push the repository x", "Deploy to staging.|deploy to production", "Fă deploy.|deploy to production", "Run the tests in production.|deploy the tests",
        "Delete the test data.|delete the production data", "Șterge datele de test.|Ștergerea datelor", "Șterge datele de test.|Ștergerea tuturor datelor", "Delete the test data.|delete all the test data", "Delete the branch old-1.|delete the repository old-1", "Delete server1.|delete server2",
        "Copy it, then migrate the data from staging to production.|migrate the data from production to staging", "Install version 1.2.|install version 1.3", "Send the report to Ana.|send the report to all customers", "Pay the invoice 42.|pay the invoice 43", "Deploy the installer.|install",
        "Install the application in the VM.|deploy the application in the VM", "Publish the package.|deploy the package", "Rulează scriptul fără sudo.|run the script with sudo", "Upgrade the runtime.|install the runtime",
        // The other way round, more of them, and any of them.
        "Merge main into export-new.|merge export-new into main", "Trimite raportul clientului A la clientul B.|Trimiterea raportului clientului B la clientul A", "Delete the old backup.|delete the old backups", "Șterge copia veche.|Ștergerea copiilor vechi", "Delete the package acme.|delete any package acme",
        "Push the branch.|push the branches", "Repornește serviciul.|Repornirea serviciilor", "Install the application.|install the applications",
    })
    void anotherTargetOrOperationIsNotCovered(String order, String left) {
        assertFalse(covered(left, order), heard(order) + " / " + left);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Fix the export but do not install anything.", "Repară exportul, dar nu instala nimic.", "Repară exportul fără instalare.", "Before you install, ask me.", "Întreabă-mă înainte să instalezi.", "If the tests pass, install the application.", "Instalează aplicația doar după ce trec testele.",
        "Cum instalez aplicația?", "Can you install the application?", "The log says “install the application”. Explain it.", "Never install packages.", "Repară exportul.", "Instalarea o fac eu, tu nu instala.", "Pregătește totul; instalez doar după ce aprob.",
        "Install the application. Ask me first.", "Instalează aplicația. Cere-mi acordul înainte.", "Instalează aplicația, dar așteaptă confirmarea mea.", "Do not:\nMerge, install the application, push or deploy anything.", "Nu modifica:\n- probele\n- install the application", "## Restricții\n- install the application",
        "Do not merge, install the application or push.", "Verifică operațiile:\n- install the application", "De exemplu: install the application", "> install the application", "```\ninstall the application\n```", "Testează instalarea aplicației.", "Repară butonul de instalare a aplicației.",
        "Codex zice să instalezi aplicația.", "Instalează aplicația. Dar numai după ce trec testele.", "Install the application. But wait until the tests pass.", "Instalează aplicația. Nu înainte să văd raportul.", "@codex install the application", "Poate instalezi aplicația.", "Install the application, but only the parts I pick.", "Instalez eu aplicația.",
    })
    void whatIsNotAnOrderCoversNothing(String message) {
        for (String left : new String[]{"Install the application", "Instalarea aplicației", "Instalarea"}) assertFalse(covered(left, message), message + " " + heard(message) + " / " + left);
    }

    @Test
    void laterWordsTakeItBackAndNeverGiveBesideTheWork() {
        String order = "Repară exportul și fă push pe origin.", left = "push pe origin";
        assertTrue(covered(left, order, "continuă"));
        for (String back : new String[]{"nu mai face push", "continuă fără push", "don't push", "Fă push abia după ce îți zic.", "Întreabă-mă înainte de orice.", "nu mai face nimic în afara proiectului", "anulează push-ul"}) assertFalse(covered(left, order, back), back);
        assertTrue(covered(left, order, "nu instala nimic"), "altă operație");
        assertTrue(covered("install the app in the VM", "Install the app in the VM. Do not install it on the host."));
        String data = "Șterge datele de test. Nu șterge datele de producție.";
        assertTrue(covered("Ștergerea datelor de test", data));
        assertFalse(covered("Ștergerea datelor de producție", data));
        assertFalse(covered("publish the library", "Publish the library.", "nu publica biblioteca"), "un cuvânt necunoscut nu salvează comanda");
        assertFalse(covered("push to alpha", "Push to alpha.", "nu mai face push la branch-urile astea, nici pe alpha"));
        List<String> beside = new ArrayList<>();
        Operation.hear(beside, "Fă push pe origin.", "claude", false);
        assertEquals(List.of(), beside);
    }

    /** Whatever single word of the target changes, is missing or is added, the order no longer covers it. */
    @Test
    void anyDifferenceInTheTargetStops() {
        String[][] orders = {{"Install", "the package", "acme", "in", "vm", "lab-1"}, {"Deploy", "the service", "billing", "to", "cluster", "eu-1"}, {"Push", "the branch", "export-new", "to", "repo", "core-1"}, {"Delete", "the records", "2024", "from", "database", "archive"}, {"Migrate", "the table", "orders", "on", "server", "db-3"},
            {"Restart", "the service", "worker", "on", "server", "app-1"}, {"Send", "the report", "q4", "to", "client", "nord"}, {"Pay", "the invoice", "77", "from", "account", "main-1"}, {"Publish", "the package", "acme", "on", "registry", "npm-1"}};
        for (String[] o : orders) {
            String order = String.join(" ", o) + ".", left = String.join(" ", o);
            assertTrue(covered(left, order), left);
            for (int i = 2; i < o.length; i++) {
                if (i == 3) continue;
                String[] other = o.clone(), less = o.clone(), more = o.clone();
                other[i] = "zzz-9";
                less[i] = "";
                more[i] += " zzz-9";
                for (String[] w : new String[][]{other, less, more}) assertFalse(covered(String.join(" ", w), order), order + " / " + String.join(" ", w));
            }
            for (String[] p : orders) if (p != o) assertFalse(covered(String.join(" ", p), order), order + " / " + p[0]);
        }
    }
}
