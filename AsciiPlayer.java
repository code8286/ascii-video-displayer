import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.concurrent.*;
import javax.sound.sampled.*;

public class AsciiPlayer extends JPanel {
    static final int W = 640, H = 360, FPS = 30;
    static final String RAMP = " .,-:;i+*ox%#@";
    final BufferedImage frame = new BufferedImage(W,H,BufferedImage.TYPE_INT_RGB);
    final JSlider columns = new JSlider(40,240,120);
    final JSlider brightness = new JSlider(-100,100,0);
    final JCheckBox colour = new JCheckBox("Colour",true);
    final JLabel status = new JLabel("Donut demo");
    final JButton pause = new JButton("Pause");
    boolean paused;
    double angle;
    Session session;

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            AsciiPlayer p = new AsciiPlayer();
            JFrame window = new JFrame("ASCII Cinema");
            window.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
            JButton open = new JButton("Open video");
            JButton demo = new JButton("Donut");
            open.addActionListener(e -> {
                JFileChooser picker = new JFileChooser();
                if (picker.showOpenDialog(window)==JFileChooser.APPROVE_OPTION)
                    p.start(picker.getSelectedFile());
            });
            demo.addActionListener(e -> p.start(null));
            p.pause.addActionListener(e -> {
                if(p.session!=null && p.session.closed){p.start(p.session.file);return;}
                p.paused = !p.paused;
                p.pause.setText(p.paused ? "Resume" : "Pause");
                if (p.session != null) p.session.pauseAudio(p.paused);
            });
            JPanel controls = new JPanel();
            for (Component c : new Component[]{open,demo,p.pause,p.colour,
                    new JLabel("Columns"),p.columns,new JLabel("Brightness"),p.brightness})
                controls.add(c);
            window.add(controls,BorderLayout.NORTH);
            window.add(p);
            window.add(p.status,BorderLayout.SOUTH);
            window.addWindowListener(new java.awt.event.WindowAdapter(){
                public void windowClosing(java.awt.event.WindowEvent e){
                    if(p.session!=null) p.session.close();
                }
            });
            window.setSize(1120,730);
            window.setMinimumSize(new Dimension(940,450));
            window.setLocationRelativeTo(null);
            window.setVisible(true);
            if(args.length>0) p.start(new File(args[0]));
            new Timer(15,e -> p.tick()).start();
        });
    }

    void start(File file) {
        if(session!=null) session.close();
        paused=false;
        pause.setText("Pause");
        session=file==null ? null : new Session(file);
        status.setText(file==null ? "Donut demo" : "Opening " + file.getName());
        if(session!=null) new Thread(session,"decoder").start();
    }

    void tick() {
        if(!paused) {
            if(session==null) {
                angle+=0.018;
                donut(angle);
            } else session.advance();
        }
        repaint();
    }

    // Project samples of a torus and keep the nearest surface at each pixel.
    void donut(double a) {
        Graphics2D g=frame.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRect(0,0,W,H);
        double[] depth=new double[W*H];
        java.util.Arrays.fill(depth,Double.NEGATIVE_INFINITY);
        double ca=Math.cos(a), sa=Math.sin(a), cb=Math.cos(a*.7), sb=Math.sin(a*.7);
        for(double u=0;u<6.29;u+=.028) {
            double x=Math.cos(u), y=Math.sin(u);
            for(double v=0;v<6.29;v+=.045) {
                double c=Math.cos(v), s=Math.sin(v), r=2+c;
                double X=r*x, Y=r*y*ca-s*sa, Z=r*y*sa+s*ca;
                double light=.25+.75*Math.max(0,(c*y*sa+s*ca)*.8-(c*y*ca-s*sa)*.6);
                int px=(int)(320+310*(X*cb-Y*sb)/(8-Z));
                int py=(int)(180+310*(X*sb+Y*cb)/(8-Z));
                if(Z<=depth[py*W+px]) continue;
                depth[py*W+px]=Z;
                g.setColor(new Color((int)(90*light),(int)(220*light),(int)(255*light)));
                g.fillOval(px-3,py-3,7,7);
            }
        }
        g.dispose();
    }

    protected void paintComponent(Graphics graphics) {
        Graphics2D g=(Graphics2D)graphics;
        g.setColor(Color.BLACK);
        g.fillRect(0,0,getWidth(),getHeight());
        double scale=Math.min(getWidth()/(double)W,getHeight()/(double)H);
        int nx=columns.getValue(), ny=Math.max(1,(int)Math.round(nx*H/(2.0*W)));
        double dx=W*scale/nx, dy=H*scale/ny;
        double left=(getWidth()-W*scale)/2, top=(getHeight()-H*scale)/2;
        g.setFont(new Font(Font.MONOSPACED,Font.BOLD,Math.max(4,(int)(dx*1.62))));
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        for(int j=0;j<ny;j++) for(int i=0;i<nx;i++) {
            int red=0, green=0, blue=0, count=0;
            for(int y=j*H/ny;y<(j+1)*H/ny;y++)
                for(int x=i*W/nx;x<(i+1)*W/nx;x++) {
                    int rgb=frame.getRGB(x,y);
                    red+=(rgb>>16)&255;
                    green+=(rgb>>8)&255;
                    blue+=rgb&255;
                    count++;
                }
            int r=red/count, b=blue/count, gr=green/count;
            int luma=(54*r+183*gr+19*b)/256;
            int value=Math.min(255,Math.max(0,luma+brightness.getValue()));
            int index=value*(RAMP.length()-1)/255;
            if(index==0) continue;
            g.setColor(colour.isSelected()?new Color(r,gr,b):Color.WHITE);
            g.drawString(RAMP.substring(index,index+1),(float)(left+i*dx),(float)(top+(j+.81)*dy));
        }
    }

    class Session implements Runnable {
        final File file;
        final BlockingQueue<byte[]> frames=new ArrayBlockingQueue<>(5);
        volatile Process video,audio;
        volatile SourceDataLine line;
        volatile boolean closed,done,audioDone;
        volatile String error;
        long time,last,number;
        volatile boolean playing;
        Session(File f){file=f;}

        synchronized Process decoder(boolean sound) throws IOException {
            if(closed) throw new IOException("Closed");
            String[] output=sound
                ? new String[]{"-vn","-af","aresample=async=1:first_pts=0","-ac","2","-ar","44100","-f","s16le","pipe:1"}
                : new String[]{"-an","-vf","fps=30:start_time=0,scale=640:360:force_original_aspect_ratio=decrease,pad=640:360:(ow-iw)/2:(oh-ih)/2","-pix_fmt","rgb24","-f","rawvideo","pipe:1"};
            ProcessBuilder pb=new ProcessBuilder("ffmpeg","-nostdin","-loglevel","error","-i",file.getAbsolutePath());
            java.util.Collections.addAll(pb.command(),output);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process p=pb.start();
            if(sound) audio=p; else video=p;
            return p;
        }

        public void run() {
            try(InputStream input=decoder(false).getInputStream()) {
                new Thread(this::sound,"audio").start();
                while(!closed) {
                    byte[] data=input.readNBytes(W*H*3);
                    if(data.length!=W*H*3) break;
                    while(!closed && !frames.offer(data,100,TimeUnit.MILLISECONDS)) {}
                }
                if(!closed && video.waitFor()!=0) error="Cannot decode this video.";
            } catch(Exception e) {
                error="Could not open video. Check FFmpeg on PATH. "+e.getMessage();
            } finally {done=true;}
        }

        void sound() {
            try(InputStream in=decoder(true).getInputStream()) {
                byte[] buf=new byte[8192];
                int n=in.readNBytes(buf,0,buf.length);
                if(n==0 || closed) return;
                AudioFormat fmt=new AudioFormat(44100,16,2,true,false);
                SourceDataLine out=AudioSystem.getSourceDataLine(fmt);
                out.open(fmt);
                synchronized(this) {
                    if(closed){out.close();return;}
                    line=out;
                    if(playing) out.start();
                }
                while(!closed && n>0) {
                    out.write(buf,0,n-n%4);
                    n=in.readNBytes(buf,0,buf.length);
                }
                if(!closed) out.drain();
            } catch(Exception ignored) {
                // Silent video or unavailable audio device uses the monotonic clock.
            } finally {
                audioDone=true;
                if(line!=null) line.close();
                if(audio!=null) audio.destroyForcibly();
            }
        }

        synchronized void pauseAudio(boolean stop) {
            last=System.nanoTime();
            playing=!stop && number>0;
            if(line!=null && !audioDone) {
                if(playing) line.start(); else line.stop();
            }
        }

        void advance() {
            long now=System.nanoTime();
            if(number==0 && !frames.isEmpty()) {
                if(line==null && !audioDone) return;
                last=now;
                playing=true;
                if(line!=null && !audioDone) line.start();
            }
            if(playing) {
                if(line!=null && !audioDone) time=line.getMicrosecondPosition();
                else time+=(now-last)/1000;
                last=now;
            }
            byte[] newest=null;
            while(number<=time*FPS/1000000) {
                byte[] data=frames.poll();
                if(data==null) break;
                newest=data;
                number++;
            }
            if(newest!=null) {
                int[] pixels=((java.awt.image.DataBufferInt)frame.getRaster().getDataBuffer()).getData();
                for(int i=0,k=0;i<pixels.length;i++)
                    pixels[i]=((newest[k++]&255)<<16)|((newest[k++]&255)<<8)|(newest[k++]&255);
                status.setText(file.getName()+"   "+time/1000000+" s   "+(line==null?"Silent":"Audio"));
            }
            if(done && frames.isEmpty() && time>=number*1000000/FPS) {
                status.setText(error!=null?error:"Finished. Open a video to play again.");
                close();
                paused=true;
                pause.setText("Replay");
            }
        }

        synchronized void close() {
            closed=true;
            if(video!=null) video.destroyForcibly();
            if(audio!=null) audio.destroyForcibly();
            if(line!=null) line.close();
        }
    }
}

