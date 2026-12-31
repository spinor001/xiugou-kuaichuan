package io.github.spinor001.xiugou;

import java.io.*;
import java.nio.charset.StandardCharsets;

public final class CaptionTrackTest {
    private static int tests;
    private static void check(boolean value){
        if(!value)throw new AssertionError("caption check "+(tests+1));
        tests++;
    }
    private static void reject(byte[] input)throws Exception{
        try{CaptionTrack.read(new ByteArrayInputStream(input));throw new AssertionError();}
        catch(IOException expected){tests++;}
    }
    public static void main(String[] args)throws Exception{
        String sample="\ufeff1\r\n00:00:01,200 --> 00:00:02,100\r\n<i>你好</i>\r\nMusic &amp; sound\r\n\r\n"+
            "2\r\n01:00:01,001 --> 01:00:03,001\r\nTest";
        for(byte[] raw:new byte[][]{sample.getBytes(StandardCharsets.UTF_8),sample.getBytes(StandardCharsets.UTF_16)}){
            CaptionTrack c=CaptionTrack.read(new ByteArrayInputStream(raw));
            check(c.at(1199).isEmpty());check(c.at(1200).equals("你好\nMusic & sound"));
            check(c.at(2100).isEmpty());check(c.at(3601001).equals("Test"));check(c.at(1520).startsWith("你好"));
            check(c.at(-1).isEmpty());
        }
        String vtt="WEBVTT\n\n00:03.4 --> 00:04.210 line:10%\n<v Name>Hi</v>\n\n00:01.01 --> 00:03.400\na";
        CaptionTrack c=CaptionTrack.read(new ByteArrayInputStream(vtt.getBytes(StandardCharsets.UTF_8)));
        check(c.at(3400).equals("Hi"));check(c.at(1010).equals("a"));check(c.at(4210).isEmpty());
        reject(new byte[0]);reject(new byte[4*1024*1024+1]);
        reject("00:04.200 --> 00:02.200\ninvalid".getBytes(StandardCharsets.UTF_8));
        System.out.println(tests+" secondary caption checks passed");
    }
}
