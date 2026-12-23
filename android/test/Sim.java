import kg.vmeste.app.*; import java.util.*; import java.util.concurrent.*; import org.json.*;
public class Sim {
  static final String[][] LIB={{"Wham!","Last Christmas","40000"},{"Би-2","Полковнику","30000"},{"Кино","Группа крови","28000"},{"A-ha","Take On Me","45000"}};
  static class U implements Engine.Player, Engine.Io, Net.Events {
    final String n; final long skew; final ScheduledExecutorService ex=Executors.newSingleThreadScheduledExecutor(); Engine e; Net net;
    int cur=-1; boolean play; double pos; long upd; long bufUntil; int loads,seeks; Random r=new Random(5); int seekLat, next=1; volatile boolean call; boolean wrongFirst;
    U(String n,long skew,int lat){this.n=n;this.skew=skew;seekLat=lat;}
    public long now(){return System.nanoTime()/1000000+skew;}
    void adv(){long t=now();if(play&&t>bufUntil)pos+=t-Math.max(upd,Math.min(bufUntil,t));upd=t;if(cur>=0&&pos>=Long.parseLong(LIB[cur][2])){cur=(cur+next)%4;pos=0;bufUntil=t+400;}}
    public Engine.Snap snap(){if(cur<0)return null;adv();Engine.Snap s=new Engine.Snap();s.artist=LIB[cur][0];s.title=LIB[cur][1];s.dur=Long.parseLong(LIB[cur][2]);s.playing=play;s.buffering=play&&now()<bufUntil;s.pos=(long)pos;s.ts=now();return s;}
    void go(int i){adv();cur=i;pos=0;play=true;bufUntil=now()+500+r.nextInt(300);upd=now();}
    public void load(String a,final String t,final int at){loads++;ex.schedule(new Runnable(){public void run(){for(int i=0;i<4;i++)if(LIB[i][1].equals(t)){go(wrongFirst&&at==0?(i+1)%4:i);}}},1200,TimeUnit.MILLISECONDS);}
    public void play(){adv();play=true;} public void pause(){adv();play=false;}
    public void seek(long ms){adv();seeks++;pos=ms;bufUntil=now()+seekLat;} public boolean inCall(){return call;}
    public void send(JSONObject m){net.send(m);} public void later(final Runnable x,long ms){ex.schedule(x,ms,TimeUnit.MILLISECONDS);}
    public void message(final JSONObject m,final long at){final long d=40+r.nextInt(60);ex.schedule(new Runnable(){public void run(){e.message(m,now());}},d,TimeUnit.MILLISECONDS);}
    public void online(final boolean on){ex.execute(new Runnable(){public void run(){e.online(on);}});}
    void join(String c)throws Exception{e=new Engine(this,this,n);net=new Net(c,new Net.Clock(){public long now(){return U.this.now();}},this);ex.scheduleAtFixedRate(new Runnable(){public void run(){try{e.tick();}catch(Throwable t){t.printStackTrace();}}},400,400,TimeUnit.MILLISECONDS);}
    <T> T on(Callable<T> c)throws Exception{return ex.submit(c).get();}
  }
  static U a=new U("Макс",0,500),b=new U("Аня",999000,900);
  static void show(String l)throws Exception{
    final Callable<double[]> ca=new Callable<double[]>(){public double[] call(){a.adv();return new double[]{a.pos,a.now()-a.skew,a.cur,a.play?1:0};}},cb=new Callable<double[]>(){public double[] call(){b.adv();return new double[]{b.pos,b.now()-b.skew,b.cur,b.play?1:0};}};
    double[] x=a.on(ca),y=b.on(cb);System.out.printf("%-28s A%d%s B%d%s diff=%.0fms loadsA/B=%d/%d seeksA/B=%d/%d%n   A: %s%n   B: %s%n",l,(int)x[2],x[3]>0?">":"|",(int)y[2],y[3]>0?">":"|",y[0]-x[0]-(x[3]>0?y[1]-x[1]:0),a.loads,b.loads,a.seeks,b.seeks,a.e.status,b.e.status);}
  static void w(int s)throws Exception{Thread.sleep(s*1000);}
  static void run(U u,final Runnable r)throws Exception{u.ex.submit(r).get();}
  static void remote()throws Exception{
    LIB[0]=new String[]{"Wham!","Last Christmas (из фильма «Рождество на двоих»)","30000"};for(int i=1;i<4;i++)LIB[i][2]="30000";
    b.next=2;run(b,new Runnable(){public void run(){b.go(2);}});b.join(System.getProperty("code"));
    java.io.BufferedReader in=new java.io.BufferedReader(new java.io.InputStreamReader(System.in));String l;
    while((l=in.readLine())!=null){final String c=l;run(b,new Runnable(){public void run(){
      if(c.equals("on"))b.e.setOn(true,"");if(c.equals("off"))b.e.setOn(false,"");if(c.equals("no"))b.e.decline();if(c.equals("pause"))b.pause();if(c.equals("play"))b.play();if(c.startsWith("go"))b.go(Integer.parseInt(c.substring(2)));
      b.adv();System.out.println("{\"pos\":"+b.pos+",\"wall\":"+System.currentTimeMillis()+",\"cur\":"+b.cur+",\"play\":"+b.play+",\"on\":"+b.e.on+",\"s\":"+JSONObject.quote(b.e.on?b.e.status:b.e.notice)+",\"inv\":"+JSONObject.quote(""+b.e.inviteText())+"}");}});}}
  public static void main(String[] z)throws Exception{ if(System.getProperty("code")!=null){Net.BROKERS=new String[]{"ws://127.0.0.1:9001/a"};remote();return;}
    Net.BROKERS=new String[]{"ws://127.0.0.1:9003/a","ws://127.0.0.1:9003/b"};
    a.next=1;b.next=2;
    run(a,new Runnable(){public void run(){a.go(0);}});a.join("ABCDEFGHJKMN");w(2);
    run(b,new Runnable(){public void run(){b.go(2);}});b.join("ABCDEFGHJKMN");w(6);show("both OFF");
    run(a,new Runnable(){public void run(){a.go(3);}});w(4);show("OFF: A changes track");
    run(a,new Runnable(){public void run(){a.e.setOn(true,"");}});w(5);show("A ON");System.out.println("   invite: "+b.e.inviteText());
    run(b,new Runnable(){public void run(){b.e.decline();}});w(1);System.out.println("   declined: A on="+a.e.on+" "+a.e.notice+" / B invite="+b.e.inviteText());
    run(a,new Runnable(){public void run(){a.go(0);a.e.setOn(true,"");}});w(3);System.out.println("   invite: "+b.e.inviteText());
    run(b,new Runnable(){public void run(){b.e.setOn(true,"");}});w(12);show("B accepted");
    run(a,new Runnable(){public void run(){a.pause();}});w(4);show("A pause");
    run(a,new Runnable(){public void run(){a.play();}});w(6);show("A play");
    run(b,new Runnable(){public void run(){b.pause();}});w(4);show("B pause");
    run(b,new Runnable(){public void run(){b.play();}});w(5);show("B play");
    run(b,new Runnable(){public void run(){b.go(3);}});w(11);show("B picks 3");
    run(a,new Runnable(){public void run(){a.seek(20000);}});w(7);show("A seek 20s");
    b.wrongFirst=true;run(a,new Runnable(){public void run(){a.go(1);}});w(19);show("A picks 1, B search misses");b.wrongFirst=false;
    w(10);show("near/after end");w(9);show("auto-advance A -> 2");
    b.call=true;run(b,new Runnable(){public void run(){b.pause();}});w(3);show("B in call");b.call=false;w(6);show("B call over");
    run(b,new Runnable(){public void run(){b.e.setOn(false,"");}});w(2);run(b,new Runnable(){public void run(){b.go(1);}});w(3);show("B stopped, picks own");System.out.println("   A on="+a.e.on+" "+a.e.notice+" B on="+b.e.on+" invite="+b.e.inviteText());
    a.e.bye();Thread.sleep(300);a.net.close();a.ex.shutdown();w(4);System.out.println("A left: B "+b.play+" "+b.e.status);System.exit(0);
  }
}
