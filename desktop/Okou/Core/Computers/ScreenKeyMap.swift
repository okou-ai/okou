/// The viewer and the screen helper use the same X11 keysyms. Shortcuts
/// carry the base physical key and separate modifiers, even when the local
/// keyboard generates a different character (for example, Shift-1).
public enum ScreenKeyMap {
  static let escapeCode: UInt16 = 53
  static let escapeSymbol: UInt32 = 0xff1b
  // Use the X11 layer modifier ISO_Level5_Shift for Fn on Mac. XF86XK_Fn
  // exceeds the OKS2 key limit and makes existing hosts close the stream.
  public static let fnSymbol = 0xfe11
  static let functionKeys: [UInt16] = [
    122, 120, 99, 118, 96, 97, 98, 100, 101, 109, 103, 111, 105, 107, 113, 106, 64, 79, 80, 90,
  ]
  static let symbols: [UInt16: UInt32] = {
    var map: [UInt16: UInt32] = [
      36: 0xff0d, 48: 0xff09, 51: 0xff08, escapeCode: escapeSymbol, 115: 0xff50,
      116: 0xff55, 117: 0xffff, 119: 0xff57, 121: 0xff56, 123: 0xff51, 124: 0xff53,
      125: 0xff54, 126: 0xff52,
      // Numeric keypad
      65: 0xffae, 67: 0xffaa, 69: 0xffab, 71: 0xff0b, 75: 0xffaf, 76: 0xff8d,
      78: 0xffad, 81: 0xffbd, 82: 0xffb0, 83: 0xffb1, 84: 0xffb2, 85: 0xffb3,
      86: 0xffb4, 87: 0xffb5, 88: 0xffb6, 89: 0xffb7, 91: 0xffb8, 92: 0xffb9,
    ]
    for (index, code) in functionKeys.enumerated() { map[code] = 0xffbe + UInt32(index) }
    let keys = #"asdfghjklzxcvbnmqwertyuiop1234567890-=[]\;',./` "#
    let codes: [UInt16] = [
      0, 1, 2, 3, 5, 4, 38, 40, 37, 6, 7, 8, 9, 11, 45, 46, 12, 13, 14, 15, 17,
      16, 32, 34, 31, 35, 18, 19, 20, 21, 23, 22, 26, 28, 25, 29, 27, 24, 33, 30, 42,
      41, 39, 43, 47, 44, 50, 49,
    ]
    for (code, key) in zip(codes, keys.utf8) { map[code] = UInt32(key) }
    return map
  }()

  public static let codes: [Int: UInt16] = {
    var map = Dictionary(uniqueKeysWithValues: symbols.map { (Int($1), $0) })
    let modifiers: [Int: UInt16] = [
      0xffe1: 56, 0xffe2: 60, 0xffe3: 59, 0xffe4: 62, 0xffe5: 57,
      0xffe7: 55, 0xffe8: 54, 0xffe9: 58, 0xffea: 61, 0xffeb: 55, 0xffec: 54,
      fnSymbol: 63,
    ]
    for (symbol, code) in modifiers { map[symbol] = code }
    return map
  }()
}
