package dev.automodsync.client;

import dev.automodsync.Protocol.Artifact;
import dev.automodsync.catalog.Catalog.Change;
import dev.automodsync.client.Preflight.Review;
import dev.automodsync.transfer.SyncJob;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** State and widgets are owned exclusively by the render thread. */
final class SyncScreen extends Screen {
    private enum Page { REVIEW, OPTIONS, DETAILS, CONSENT, BUSY, DOWNLOAD, ERROR, FINISH }
    private static final int WHITE=0xfff4f7f8, GRAY=0xffb2c4cb, GREEN=0xff8ce1bc, GOLD=0xffffd586, RED=0xffff9994;
    private final Screen parent;
    private final ClientHooks.Attempt attempt;
    private Review review;
    private Page page=Page.REVIEW, previous=Page.REVIEW;
    private int offset, left, right, rows, top, bottom;
    private long total, missing;
    private String status="", failure="";
    private Runnable retry;
    private SyncJob job;
    private Button pause, cancel;
    private boolean allowUpdatesOnce;
    private List<Artifact> options=List.of();
    private final List<Line> lines=new ArrayList<>();
    private record Line(String value,int color) {}

    private SyncScreen(Screen parent, ClientHooks.Attempt attempt) {
        super(tr("title"));
        this.parent=parent;
        this.attempt=attempt;
    }
    SyncScreen(ClientHooks.Attempt target,Review r) {
        this(target.parent,target);
        update(r);
    }
    static SyncScreen error(Screen parent,Throwable error,Runnable retry) {
        SyncScreen screen=new SyncScreen(parent,null);
        screen.failure=message(error); screen.retry=retry; screen.page=Page.ERROR;
        return screen;
    }
    static SyncScreen restart(Screen parent,String status) {
        SyncScreen screen=new SyncScreen(parent,null);
        screen.status=status; screen.page=Page.FINISH;
        return screen;
    }
    private static String message(Throwable t) {
        while ((t instanceof CompletionException || t instanceof ExecutionException) && t.getCause()!=null) t=t.getCause();
        return (t.getClass().getSimpleName()+" · "+Objects.toString(t.getMessage(),""))
                .replaceAll("[\\p{Cntrl}\\p{Cf}§]"," ");
    }
    private static Component tr(String key,Object... args) { return Component.translatable("ams."+key,args); }
    private void update(Review r) {
        allowUpdatesOnce=false;
        review=r;
        options=r.options();
        missing=r.plan().changes().stream().filter(c -> c.previous().isEmpty()).count();
        total=r.plan().changes().stream().mapToLong(c -> c.target().size()).sum();
    }
    private void show(Page target) {
        page=target; offset=0; rebuildWidgets();
    }
    private Button button(String key, int x,int y,int w,Runnable action) {
        return addRenderableWidget(Button.builder(tr(key),b -> action.run()).bounds(x,y,w,20).build());
    }
    private void foot(String[] labels,Runnable... actions) {
        int n=labels.length;
        int w=(right-left-4*(n-1))/n;
        for (int i=0;i<n;i++) button(labels[i],left+i*(w+4),height-27,w,actions[i]);
    }
    private void move(int amount) {
        int next=Math.clamp((long)offset+amount,0,Math.max(0,count()-rows));
        if (offset!=next) { offset=next; rebuildWidgets(); }
    }
    private int count() {
        return switch(page) {
            case REVIEW,DOWNLOAD -> review.plan().changes().size();
            case OPTIONS -> options.size();
            default -> lines.size();
        };
    }
    private void line(String value,int color) {
        String rest=value.replaceAll("[\\p{Cntrl}\\p{Cf}§]"," ");
        int limit=Math.max(30,right-left-14);
        while (!rest.isEmpty()) {
            String next=font.plainSubstrByWidth(rest,limit);
            if (next.isEmpty()) break;
            lines.add(new Line(next,color)); rest=rest.substring(next.length());
        }
    }
    private static String ids(Artifact a) {
        return String.join(", ",a.mods().entrySet().stream().map(e -> e.getKey()+" "+e.getValue()).toList());
    }

    @Override protected void init() {
        left=Math.max(9,(width-456)/2); right=width-left;
        top=58; bottom=height-57;
        lines.clear(); pause=null; cancel=null;
        if (page==Page.ERROR || page==Page.FINISH || page==Page.BUSY) { top=47; bottom=height-36; }
        int h=rowHeight();
        rows=Math.max(1,(bottom-top)/h);
        switch(page) {
            case REVIEW -> {
                boolean conflicts=!review.plan().conflicts().isEmpty();
                boolean permission=review.needsUpdatePermission() && !allowUpdatesOnce;
                String apply=total==0 ? "join" : (permission ? "manual" : "review");
                int w=(right-left-8)/3;
                button(apply,left,height-27,w,() -> {
                    if (permission) { allowUpdatesOnce=true; rebuildWidgets(); }
                    else show(Page.CONSENT);
                }).active=!conflicts;
                button("optional",left+w+4,height-27,w,() -> show(Page.OPTIONS)).active=!options.isEmpty();
                button("cancel",right-w,height-27,w,this::onClose);
            }
            case OPTIONS -> {
                for (int i=offset;i<Math.min(options.size(),offset+rows);i++) {
                    Artifact file=options.get(i);
                    boolean yes=review.selected().contains(file.sha256());
                    button(yes ? "yes":"no",right-51,top+(i-offset)*h,50,() -> toggle(file));
                }
                foot(new String[]{"back","cancel"},() -> show(Page.REVIEW),this::onClose);
            }
            case DETAILS -> {
                review.plan().conflicts().forEach(c -> line("! "+c,RED));
                review.signed().manifest().warnings().forEach(c -> line("· "+c,GOLD));
                review.plan().warnings().forEach(c -> line("· "+c,GOLD));
                line(review.address(),WHITE);
                line(review.files().toASCIIString(),GRAY);
                line(tr("key").getString(),GREEN);
                line(review.signed().fingerprint(),WHITE);
                for (Change c : review.plan().changes()) {
                    line(tr(c.reason()).getString()+"  "+ids(c.target())+"  "+bytes(c.target().size()),GREEN);
                    for (var old : c.previous()) line("− "+old.path().getFileName()+"  "+ids(old.artifact()),GOLD);
                    line("SHA-256  "+c.target().sha256(),GRAY);
                    c.target().provides().forEach((id,v) -> line("↳ "+id+" "+v,GRAY));
                    for (var d : c.target().dependencies())
                        line((d.incompatible() ? d.optional() ? "~ " : "× " : d.optional() ? "? " : "+ ")+d.id()+" "+d.range(),GRAY);
                }
                foot(new String[]{"back"},() -> show(previous));
            }
            case CONSENT -> {
                top=42; bottom=height-57; rows=Math.max(1,(bottom-top)/rowHeight());
                boolean pinned=review.settings().trustedServers.containsKey(review.address());
                line(tr(total==0 ? "trust_only":"risk").getString(),GOLD);
                line(tr(pinned ? "verified":"verify").getString(),pinned ? GREEN : WHITE);
                line(review.address()+" · "+review.files().getScheme()+"://"+review.files().getRawAuthority(),WHITE);
                String hash=review.signed().fingerprint();
                line("SHA-256  "+hash.substring(0,32),GREEN);
                line("                "+hash.substring(32),GREEN);
                foot(new String[]{total==0 ? "trust_join":"accept","back"},this::start,() -> show(Page.REVIEW));
            }
            case BUSY -> line(tr("working").getString(),WHITE);
            case DOWNLOAD -> {
                int w=(right-left-4)/2;
                pause=button(job.paused() ? "resume":"pause",left,height-27,w,() -> {
                    if (job.paused()) job.resume(); else job.pause();
                    rebuildWidgets();
                });
                cancel=button("cancel",right-w,height-27,w,this::onClose);
            }
            case ERROR -> {
                line(tr("failed").getString(),RED);
                line(failure,WHITE);
                if (retry!=null) foot(new String[]{"retry","cancel"},retry,this::onClose);
                else foot(new String[]{"back"},this::onClose);
            }
            case FINISH -> {
                line(tr(status).getString(),GREEN);
                line(tr("relaunch").getString(),WHITE);
                if (!failure.isEmpty()) line(failure,GOLD);
                foot(new String[]{"quit"},() -> minecraft.stop());
            }
        }
        offset=Math.clamp(offset,0,Math.max(0,count()-rows));
        if (bottom==height-57) {
            int y=height-53;
            button("prev",left,y,26,() -> move(-rows)).active=offset>0;
            button("next",left+30,y,26,() -> move(rows)).active=offset+rows<count();
            if (page==Page.REVIEW || page==Page.DOWNLOAD)
                button("details",right-88,y,88,() -> { previous=page; show(Page.DETAILS); });
        }
    }
    private int rowHeight() {
        return switch (page) {
            case REVIEW,DOWNLOAD,OPTIONS -> 23;
            default -> 12;
        };
    }
    private void toggle(Artifact file) {
        var selected=new HashSet<>(review.selected());
        if (!selected.remove(file.sha256())) selected.add(file.sha256());
        int keep=offset;
        show(Page.BUSY);
        ClientHooks.worker(() -> review.select(selected),r -> {
            if (minecraft.screen!=this) return;
            update(r); page=Page.OPTIONS; offset=keep; rebuildWidgets();
        },this::fail);
    }
    private void fail(Throwable e) {
        if (minecraft.screen!=this) return;
        failure=message(e); retry=() -> show(Page.REVIEW); job=null; show(Page.ERROR);
    }
    private void start() {
        var c=review.settings();
        failure="";
        if (total==0) {
            show(Page.BUSY);
            ClientHooks.worker(() -> { review.authorize(ClientHooks.game(),allowUpdatesOnce); return true; },
                    ok -> { if (minecraft.screen==this) attempt.connect(); }, this::fail);
            return;
        }
        var active=new SyncJob(ClientHooks.game(),review.files(),review.plan(),c.parallelism,
                c.bytesPerSecond,c.retries,c.allowDeferred).archiveBackups(c.archiveBackups);
        job=active; show(Page.DOWNLOAD);
        ClientHooks.worker(() -> {
            var game=ClientHooks.game();
            review.authorize(game,allowUpdatesOnce);
            SyncJob.Result result=active.run();
            String warning="";
            if (c.autoReconnect) {
                try {
                    ClientConfig.schedule(game,new ClientConfig.Rejoin(review.address(),attempt.data.name,
                            review.signed().fingerprint(),System.currentTimeMillis()));
                } catch (IOException problem) { warning=message(problem); }
            }
            return new Installed(result,warning);
        },done -> {
            ClientHooks.restart(); job=null;
            failure=done.warning.isEmpty() ? "" : tr("rejoin_failed").getString()+" "+done.warning;
            status=done.result==SyncJob.Result.DEFERRED ? "deferred" : "done";
            if (minecraft.screen==this) show(Page.FINISH);
        },this::fail);
    }
    private record Installed(SyncJob.Result result,String warning) {}
    @Override public void onClose() {
        if (page==Page.FINISH || page==Page.BUSY) return;
        if (page==Page.DETAILS) { show(previous); return; }
        if (page==Page.CONSENT) { show(Page.REVIEW); return; }
        if (job!=null && !job.cancel()) return;
        minecraft.setScreen(parent);
    }
    @Override public boolean mouseScrolled(double x,double y,double dx,double dy) {
        if (dy!=0) move(dy<0 ? 1:-1);
        return true;
    }
    private static String bytes(long n) {
        if (n<1024) return n+" B";
        int u=0; double value=n;
        while (value>=1024 && u<3) { value/=1024; u++; }
        return String.format(Locale.ROOT,"%.1f %s",value,new String[]{"B","KiB","MiB","GiB"}[u]);
    }
    private void text(GuiGraphics g,String s,int x,int y,int width,int color) {
        if (width<=0) return;
        if (font.width(s)>width) s=font.plainSubstrByWidth(s,Math.max(1,width-9))+"…";
        g.drawString(font,s,x,y,color);
    }
    private void bar(GuiGraphics g,int x,int y,int w,long value,long max) {
        g.fill(x,y,x+w,y+3,0xff334753);
        g.fill(x,y,x+(int)(w*Math.clamp((double)value/Math.max(1,max),0,1)),y+3,GREEN);
    }
    @Override public void renderBackground(GuiGraphics g,int mx,int my,float delta) {
        super.renderBackground(g,mx,my,delta);
        g.fill(left,7,right,bottom,0xda10191f);
        g.fill(left,7,left+3,top-5,0xff5dd8a9);
    }
    @Override public void render(GuiGraphics g,int mx,int my,float delta) {
        super.render(g,mx,my,delta);
        int w=right-left;
        String titleText=getTitle().getString();
        if (review!=null) titleText+="  /  "+review.signed().manifest().serverName();
        text(g,titleText,left+9,13,w-16,WHITE);
        if (page==Page.DOWNLOAD) {
            long done=job.completed(), speed=job.speed();
            String eta=speed>0 ? (Math.max(0,total-done)/speed)+" s" : "—";
            String s=job.committing() ? tr("committing").getString() :
                    tr("progress",bytes(done),bytes(total),bytes(speed),eta).getString();
            text(g,s,left+9,28,w-15,GREEN);
            bar(g,left+9,44,w-18,done,total);
            pause.active=cancel.active=!job.committing();
        } else if (page==Page.REVIEW || page==Page.OPTIONS || page==Page.DETAILS) {
            text(g,tr("count",missing,review.plan().changes().size()-missing,bytes(total)).getString(),left+9,27,w-14,GRAY);
            boolean blocked=!review.plan().conflicts().isEmpty();
            String tip=page==Page.OPTIONS ? tr("choose").getString() : page==Page.DETAILS ? tr("details").getString() :
                    blocked ? tr("blocked",review.plan().conflicts().size()).getString() :
                    review.needsUpdatePermission() && !allowUpdatesOnce ? tr("updates_off").getString() : review.address();
            text(g,tip,left+9,41,w-15,blocked ? RED:GREEN);
        } else {
            text(g,tr(page.name().toLowerCase(Locale.ROOT)+"_title").getString(),left+9,27,w-16,GRAY);
        }
        for (int index=offset; index<Math.min(offset+rows,count()); index++) {
            int y=top+(index-offset)*rowHeight();
            if (page==Page.OPTIONS) {
                Artifact a=options.get(index);
                text(g,ids(a)+"  ·  "+bytes(a.size()),left+6,y+6,w-62,review.selected().contains(a.sha256()) ? GREEN:WHITE);
            } else if (page==Page.REVIEW || page==Page.DOWNLOAD) {
                Change c=review.plan().changes().get(index);
                Artifact a=c.target();
                g.fill(left+3,y,right-3,y+21,index%2==0 ? 0xff23343d:0xff1d2a33);
                String size=bytes(a.size());
                int sizeW=font.width(size);
                text(g,ids(a),left+8,y+2,w-sizeW-22,WHITE);
                g.drawString(font,size,right-8-sizeW,y+2,GRAY);
                if (page==Page.DOWNLOAD) bar(g,left+8,y+14,w-16,job.completed(a.sha256()),a.size());
                else {
                    String old=c.previous().isEmpty() ? "" : "   "+ids(c.previous().getFirst().artifact())+" → "+ids(a);
                    text(g,tr(c.reason()).getString()+old,left+8,y+12,w-16,c.previous().isEmpty() ? GREEN:GOLD);
                }
            } else {
                Line l=lines.get(index);
                text(g,l.value,left+7,y+1,w-14,l.color);
            }
        }
        if (bottom==height-57 && count()>0) {
            text(g,(offset+1)+"–"+Math.min(offset+rows,count())+" / "+count(),left+64,height-47,w-160,GRAY);
        }
    }
}
