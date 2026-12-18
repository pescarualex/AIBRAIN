package com.aibrain.desktop;

import javafx.application.Application;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * AIBRAIN desktop: the Memory tab is a responsive, read-only browser for the local database;
 * the Chat tab is the Claude Code + Codex project chat (the same threads as `dual-cli`).
 */
public class App extends Application {
    private static final int PAGE_SIZE=100;
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"aibrain-reader");t.setDaemon(true);return t;});
    private final MemoryDao dao=new MemoryDao();
    private final ListView<MemoryDao.Topic> topics=new ListView<>();
    private final ListView<MemoryDao.Hit> hits=new ListView<>();
    private final ListView<MemoryDao.Memory> memories=new ListView<>();
    private final StackPane listArea=new StackPane();
    private final VBox detail=new VBox(4);
    private final ScrollPane scroll=new ScrollPane(detail);
    private final TextField search=new TextField(), project=new TextField(), since=new TextField();
    private final ComboBox<String> source=new ComboBox<>();
    private final ComboBox<String> searchMode=new ComboBox<>();
    private final Label stats=new Label(), status=new Label("Select a topic or search result."), pageInfo=new Label(), links=new Label();
    private final Button previous=new Button("← Previous"), next=new Button("Next →");
    private ChatPane chat;
    private final PhoneAccess phone=new PhoneAccess();
    /** A desktop notification when an agent finishes, in any project (TASK-296). */
    private AnswerNotifier notifier;
    private String session; private int rangeStart,rangeEnd,lastSeq,firstSeq; private long selectionVersion=0,queryVersion=0;

    @Override public void start(Stage stage) {
        com.aibrain.chat.MemoryIndexer.schedule();   // the memory kept up to date, once an hour
        Label brand=new Label("AIBRAIN");brand.getStyleClass().add("wordmark");stats.getStyleClass().add("stats");
        search.setPromptText("Search memory…"); project.setPromptText("Project filter");project.setPrefWidth(150);since.setPromptText("Since: YYYY-MM-DD");since.setPrefWidth(205);
        source.getItems().addAll("All sources","Claude Code","Claude AI","Codex","AIBRAIN Chat");source.getSelectionModel().selectFirst();
        searchMode.getItems().addAll("Words","Meaning (local)");searchMode.getSelectionModel().selectFirst();
        Button find=new Button("Search"),refresh=new Button("Refresh"),memoryButton=new Button("Memories"),topicsButton=new Button("Topics");
        find.setOnAction(e->onSearch());search.setOnAction(e->onSearch());project.setOnAction(e->onSearch());since.setOnAction(e->onSearch());
        source.setOnAction(e->{if(!search.getText().isBlank())onSearch();});
        refresh.setOnAction(e->refresh());
        topicsButton.setOnAction(e->{search.clear();listArea.getChildren().setAll(topics);status.setText("Showing topics.");});
        memoryButton.setOnAction(e->showMemories());
        HBox.setHgrow(search,Priority.ALWAYS);
        HBox titleBar=new HBox(10,brand,stats,topicsButton,memoryButton,refresh);titleBar.setAlignment(Pos.CENTER_LEFT);
        HBox searchBar=new HBox(10,search,find);searchBar.setAlignment(Pos.CENTER_LEFT);
        HBox filterBar=new HBox(10,searchMode,source,project,since);filterBar.setAlignment(Pos.CENTER_LEFT);
        VBox top=new VBox(8,titleBar,searchBar,filterBar);top.getStyleClass().add("topbar");top.setPadding(new Insets(11,14,11,16));
        topics.setCellFactory(lv->new ListCell<>() { @Override protected void updateItem(MemoryDao.Topic t,boolean empty){super.updateItem(t,empty);if(empty||t==null){setText(null);return;}setText(t.date()+"  ·  "+shortProject(t.project())+"  ·  "+sourceLabel(t.source())+(t.stale()?"  ·  needs refresh":"")+"\n"+t.label()+(t.sub()==null?"":"\n"+t.sub()));setWrapText(true);} });
        hits.setCellFactory(lv->new ListCell<>() { @Override protected void updateItem(MemoryDao.Hit h,boolean empty){super.updateItem(h,empty);if(empty||h==null){setText(null);return;}setText(h.date()+"  ·  "+h.kind()+"\n"+h.title()+"\n"+h.snippet());setWrapText(true);} });
        memories.setCellFactory(lv->new ListCell<>() { @Override protected void updateItem(MemoryDao.Memory m,boolean empty){super.updateItem(m,empty);if(empty||m==null){setText(null);return;}setText(m.kind()+" · "+m.state()+" · "+m.attribution()+" · "+(m.verified()?"source verified":"source changed or missing")+"\n"+m.content());setWrapText(true);} });
        topics.setPlaceholder(new Label("No topics yet. Run memory indexing."));hits.setPlaceholder(new Label("No matches."));
        topics.getSelectionModel().selectedItemProperty().addListener((o,a,t)->{if(t!=null)open(t.sessionId(),t.startSeq(),t.endSeq(),t.startSeq()<0?0:t.startSeq(),-1);});
        hits.getSelectionModel().selectedItemProperty().addListener((o,a,h)->{if(h!=null)open(h.sessionId(),0,-1,Math.max(0,h.seq()-30),h.seq());});
        memories.setPlaceholder(new Label("No structured memories yet."));
        memories.getSelectionModel().selectedItemProperty().addListener((o,a,m)->{if(m!=null){
            if(m.verified()) open(m.sessionId(),0,-1,Math.max(0,m.seq()-30),m.seq());
            else {session=null;selectionVersion++;detail.getChildren().clear();previous.setDisable(true);next.setDisable(true);pageInfo.setText("");status.setText("Source changed or missing; the old position cannot be trusted.");}
            long selected=selectionVersion;run(()->dao.links(m.id()),items->{if(selected==selectionVersion){links.setText(items.isEmpty()?"No relationships.":String.join("\n",items));}});
        }});
        listArea.getChildren().add(topics);
        detail.getStyleClass().add("detail");detail.setFillWidth(true);detail.setPadding(new Insets(14,16,20,16));scroll.getStyleClass().add("detail-scroll");scroll.setFitToWidth(true);
        previous.setDisable(true);next.setDisable(true);previous.setOnAction(e->loadPage(firstSeq,true,-1));next.setOnAction(e->loadPage(lastSeq+1,false,-1));
        pageInfo.getStyleClass().add("stats");
        HBox nav=new HBox(10,previous,next,pageInfo);nav.setPadding(new Insets(8));nav.setAlignment(Pos.CENTER_LEFT);
        links.setWrapText(true);links.getStyleClass().add("stats");links.setPadding(new Insets(4,8,4,8));
        VBox right=new VBox(links,scroll,nav);VBox.setVgrow(scroll,Priority.ALWAYS);
        SplitPane split=new SplitPane(listArea,right);split.setDividerPositions(0.40);
        status.getStyleClass().add("stats");status.setPadding(new Insets(5,12,5,12));
        BorderPane memoryView=new BorderPane();memoryView.setTop(top);memoryView.setCenter(split);memoryView.setBottom(status);
        // The Chat tab is built when first opened: it opens the database for writing and loads WebKit.
        Tab memoryTab=new Tab("Memorie",memoryView),chatTab=new Tab("Chat");
        memoryTab.setClosable(false);chatTab.setClosable(false);
        chatTab.selectedProperty().addListener((o,a,on)->{if(on&&chat==null){chat=new ChatPane(getHostServices(),phone);chatTab.setContent(chat);}});
        TabPane root=new TabPane(memoryTab,chatTab);root.getStyleClass().add("main-tabs");
        stage.setOnCloseRequest(e->{
            if(chat==null||!chat.busyHere())return;
            Alert ask=new Alert(Alert.AlertType.CONFIRMATION,"Un agent pornit din această fereastră încă lucrează. Dacă închizi aplicația, se oprește: în fir rămâne ca tură întreruptă, cu pașii făcuți, și îi poți scrie să continue. (Cei porniți de pe telefon continuă.)",ButtonType.CANCEL,ButtonType.OK);
            ask.setHeaderText("Închizi AIBRAIN?");ask.initOwner(stage);
            if(ask.showAndWait().orElse(ButtonType.CANCEL)!=ButtonType.OK)e.consume();
        });
        // Open no larger than ~90% of the screen, so every window edge is reachable for resizing.
        var vb=javafx.stage.Screen.getPrimary().getVisualBounds();
        Scene scene=new Scene(WindowResize.wrap(stage,root),Math.min(1600,Math.floor(vb.getWidth()*0.9)),Math.min(1000,Math.floor(vb.getHeight()*0.88)));var css=getClass().getResource("style.css");if(css!=null)scene.getStylesheets().add(css.toExternalForm());
        stage.setTitle("AIBRAIN");stage.setMinWidth(780);stage.setMinHeight(500);
        for(String res:new String[]{"icon-256.png","icon-64.png"}){var in=getClass().getResourceAsStream(res);if(in!=null)stage.getIcons().add(new javafx.scene.image.Image(in));}
        stage.setScene(scene);stage.show();refresh();
        // The phone access was on when the app was last closed: turn it on again (quietly if Tailscale is down).
        if(phone.wanted())phone.start(h->{},ex->System.err.println("aibrain: accesul de pe telefon nu a pornit: "+ex.getMessage()));
        notifier=new AnswerNotifier(
            id->stage.isFocused()&&chatTab.isSelected()&&chat!=null&&chat.showing(id),
            (r,t)->{
                stage.setIconified(false);stage.show();stage.toFront();stage.requestFocus();
                root.getSelectionModel().select(chatTab);
                if(chat!=null)chat.openThread(r,t);
            });
        notifier.start();
    }
    private String selectedSource(){return switch(source.getValue()){case "Claude Code"->"claude_code";case "Claude AI"->"claude_ai";case "Codex"->"codex";case "AIBRAIN Chat"->"aibrain_chat";default->"";};}
    private static String sourceLabel(String s){return s==null?"":s.replace('_',' ');}
    private void refresh(){
        long request=++queryVersion;
        run(()->new Snapshot(dao.stats(),dao.recentTopics()),result->{if(request!=queryVersion)return;var s=result.stats();stats.setText(s.sessions()+" sessions · "+s.messages()+" messages · "+s.facts()+" facts · "+s.pending()+" pending · "+s.embeddings()+" vectors");topics.getItems().setAll(result.topics());if(search.getText().isBlank()){listArea.getChildren().setAll(topics);status.setText("Memory refreshed.");}else onSearch();});
    }
    private record Snapshot(MemoryDao.Stats stats,List<MemoryDao.Topic> topics) {}
    private void showMemories(){long request=++queryVersion;status.setText("Loading structured memories…");run(()->dao.memories(),items->{if(request!=queryVersion)return;memories.getItems().setAll(items);listArea.getChildren().setAll(memories);status.setText(items.size()+" structured memories.");});}
    private void onSearch(){
        String q=search.getText().trim();long request=++queryVersion;
        if(q.isEmpty()){listArea.getChildren().setAll(topics);status.setText("Showing topics.");return;}
        String src=selectedSource(),proj=project.getText().trim(),after=since.getText().trim();boolean semantic="Meaning (local)".equals(searchMode.getValue());
        if(!after.isEmpty())try{java.time.LocalDate.parse(after);}catch(java.time.format.DateTimeParseException e){status.setText("Enter a valid date in YYYY-MM-DD format.");return;}
        String env=System.getenv("AIBRAIN_EMBED_MODEL");String model=env==null||env.isBlank()?"bge-m3":env;
        status.setText(semantic?"Searching locally with "+model+"…":"Searching…");
        run(()->semantic?new SemanticSearch(dao).search(q,model,src,proj,after,60):dao.search(q,60,src,proj,after),result->{if(request!=queryVersion)return;hits.getItems().setAll(result);listArea.getChildren().setAll(hits);status.setText(result.size()+" results"+(semantic?" · semantic similarity, verify the source":"")+".");});
    }
    private void open(String id,int start,int end,int anchor,int highlight){links.setText("");session=id;rangeStart=Math.max(0,start);rangeEnd=end;selectionVersion++;loadPage(anchor,false,highlight);}
    private void loadPage(int anchor,boolean before,int highlight){
        if(session==null)return;long request=++selectionVersion;String sid=session;int start=rangeStart,end=rangeEnd;
        previous.setDisable(true);next.setDisable(true);status.setText("Loading messages…");
        run(()->dao.page(sid,start,end,anchor,before,PAGE_SIZE+1),items->{
            if(request!=selectionVersion)return;
            boolean extra=items.size()>PAGE_SIZE;
            List<MemoryDao.Message> shown=extra?(before?items.subList(1,items.size()):items.subList(0,PAGE_SIZE)):items;
            render(shown,highlight);
            if(shown.isEmpty()){pageInfo.setText("No messages in this range.");previous.setDisable(true);next.setDisable(true);return;}
            firstSeq=shown.get(0).seq();lastSeq=shown.get(shown.size()-1).seq();
            previous.setDisable(firstSeq<=start);next.setDisable(before?false:!extra);
            pageInfo.setText("Messages "+firstSeq+"–"+lastSeq);status.setText("Session: "+sid);
        });
    }
    private void render(List<MemoryDao.Message> msgs,int highlight){
        detail.getChildren().clear();Node target=null;
        for(MemoryDao.Message m:msgs){String txt=m.text()==null?"":m.text();boolean tool=txt.startsWith("[tool-result]")||txt.startsWith("[tool:");boolean user="user".equalsIgnoreCase(m.role());
            Label bubble=new Label(txt);bubble.setWrapText(true);bubble.getStyleClass().add(tool?"tool-note":"bubble");if(!tool)bubble.getStyleClass().add(user?"bubble-user":"bubble-assistant");if(m.seq()==highlight)bubble.getStyleClass().add("bubble-match");
            bubble.maxWidthProperty().bind(scroll.widthProperty().multiply(tool?0.92:0.74));HBox row=new HBox(bubble);row.setAlignment(user&&!tool?Pos.CENTER_RIGHT:Pos.CENTER_LEFT);detail.getChildren().add(row);if(m.seq()==highlight)target=row;
        }
        scroll.setVvalue(0);
        if(target!=null){
            Node selected=target;long version=selectionVersion;
            javafx.animation.PauseTransition afterLayout=new javafx.animation.PauseTransition(javafx.util.Duration.millis(120));
            afterLayout.setOnFinished(e->{
                if(version!=selectionVersion || selected.getParent()!=detail)return;
                detail.applyCss();detail.layout();
                double available=detail.getBoundsInLocal().getHeight()-scroll.getViewportBounds().getHeight();
                if(available>0)scroll.setVvalue(Math.max(0,Math.min(1,selected.getBoundsInParent().getMinY()/available)));
            });
            afterLayout.play();
        }
    }
    @FunctionalInterface private interface Checked<T>{T get() throws Exception;}
    private <T> void run(Checked<T> action,java.util.function.Consumer<T> success){Task<T> task=new Task<>(){@Override protected T call()throws Exception{return action.get();}};task.setOnSucceeded(e->success.accept(task.getValue()));task.setOnFailed(e->{Throwable x=task.getException();status.setText("Could not read memory: "+(x==null?"unknown error":x.getMessage()));});worker.submit(task);}
    static String shortProject(String project){if(project==null||project.isBlank())return "";String[] parts=project.split("-");for(int i=parts.length-1;i>=0;i--)if(!parts[i].isBlank())return parts[i];return project;}
    @Override public void stop(){worker.shutdownNow();phone.stop(false);if(notifier!=null)notifier.close();if(chat!=null)chat.close();}
    public static void main(String[] args){launch(args);}
}
