package com.tamadroid

/** Тонкая обёртка над libtamadroid (оригинальная TamaLIB + HAL). */
object Native {
    init { System.loadLibrary("tamadroid") }

    external fun start()
    external fun loadRom(data: ByteArray): Boolean
    external fun coldStart()
    external fun reset()
    external fun setPower(on: Boolean)
    external fun setPaused(p: Boolean)
    external fun setSpeed(s: Float)
    /** 0 = A (лево), 1 = B (центр), 2 = C (право) */
    external fun button(id: Int, pressed: Boolean)
    /** 32×16 пикселей + 8 иконок; false — экран погашен */
    external fun frame(out: ByteArray): Boolean
    /** 40×16 сырая видеопамять */
    external fun rawLcd(out: ByteArray): Boolean
    external fun pc(): Int
    /** Частота в децигерцах, 0 — тишина */
    external fun soundFreq(): Int
    external fun shock(kind: Int, strength: Int)
    external fun romRead(addr: Int): Int
    external fun romWrite(addr: Int, word: Int): Boolean
    external fun peek(addr: Int): Int
    external fun poke(addr: Int, v: Int): Boolean
    external fun saveState(): ByteArray?
    external fun loadState(data: ByteArray): Boolean
}
