package com.borpborp.vexora.core;

public class Helpers {
    public static boolean isAsciiDigit(char ch) {
        return ch >= '0' && ch <= '9';
    }

    public static boolean isAsciiLetter(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    public static boolean isAsciiLetterOrDigit(char ch) {
        return isAsciiLetter(ch) || isAsciiDigit(ch);
    }
}
