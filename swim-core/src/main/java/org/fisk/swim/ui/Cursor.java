package org.fisk.swim.ui;

import java.util.regex.Pattern;

import org.fisk.swim.terminal.TerminalCursorShape;
import org.fisk.swim.text.BufferContext;
import org.fisk.swim.text.TextLayout.Line;

public class Cursor {
    private int _x;
    private int _y;
    private int _position;
    private int _lastX;
    private TerminalCursorShape _shape = TerminalCursorShape.BLOCK;

    private BufferContext _bufferContext;

    private void calculate() {
        var point = getPoint();
        _x = point.getX();
        _y = point.getY();
        _bufferContext.getBufferView().setNeedsRedraw();
        var window = Window.getInstance();
        if (window != null) {
            window.requestLinkedCursorRedraw(_bufferContext);
        }
    }

    public Cursor(BufferContext bufferContext) {
        _bufferContext = bufferContext;
    }

    private Point getPoint() {
        var textLayout = _bufferContext.getTextLayout();
        var line = textLayout.getLogicalLineAt(_position);
        var index = line.getIndex(_position);
        return Point.create(index, line.getY());
    }

    public int getUpPosition(int position, int lastX) {
        return 0;
    }

    public int getX() {
        return _x;
    }

    public int getXOnScreen() {
        return absoluteOrigin().getX() + _x;
    }

    public int getYRelative() {
        return _y - _bufferContext.getBufferView().getStartLine();
    }

    public int getYOnScreen() {
        return absoluteOrigin().getY() + getYRelative();
    }

    public int getYAbsolute() {
        return _y;
    }

    public int getPosition() {
        return _position;
    }

    public TerminalCursorShape getShape() {
        return _shape;
    }

    public void setShape(TerminalCursorShape shape) {
        _shape = shape == null ? TerminalCursorShape.BLOCK : shape;
    }

    public void goBack() {
        if (_position > 0) {
            --_position;
        }
        calculate();
        _lastX = _x;
    }

    public void goForward() {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        if (_position < buffer.getLength()) {
            ++_position;
        }
        calculate();
        _lastX = _x;
    }

    public void goLeft() {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        if (_position > 0) {
            String characterBefore = buffer.getCharacter(_position - 1);
            --_position;
            if (characterBefore.equals("\n")) {
                ++_position;
            }
        }
        calculate();
        Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
        _lastX = _x;
    }

    public void goRight() {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        if (_position < buffer.getLength()) {
            String characterBefore = buffer.getCharacter(_position);
            ++_position;
            if (characterBefore.equals("\n")) {
                --_position;
            }
        }
        calculate();
        Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
        _lastX = _x;
    }

    public void goUp() {
        var textLayout = _bufferContext.getTextLayout();
        var position = _position;
        var line = textLayout.getLogicalLineAt(position);
        var prevLine = line.getPrev();
        if (prevLine == null) {
            return;
        }
        var glyph = prevLine.getGlyphAt(_lastX);
        if (glyph == null) {
            glyph = prevLine.getLastGlyph(true);
            if (glyph != null) {
                _position = glyph.getPosition() + 1;
            } else {
                _position = prevLine.getStartPosition();
            }
        } else {
            _position = glyph.getPosition();
        }
        calculate();
        Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
    }

    public void goDown() {
      var textLayout = _bufferContext.getTextLayout();
      var position = _position;
      var line = textLayout.getLogicalLineAt(position);
      var nextLine = line.getNext();
      if (nextLine == null) {
          return;
      }
      var glyph = nextLine.getGlyphAt(_lastX);
      if (glyph == null) {
          glyph = nextLine.getLastGlyph(true);
          if (glyph != null) {
              _position = glyph.getPosition() + 1;
          } else {
              _position = nextLine.getStartPosition();
          }
      } else {
          _position = glyph.getPosition();
      }
      calculate();
      Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
    }

    public void goEndOfLine() {
        var textLayout = _bufferContext.getTextLayout();
        var position = _position;
        var line = textLayout.getPhysicalLineAt(position);
        var glyph = line.getLastGlyph(false);
        if (glyph == null) {
            _position = line.getStartPosition();
        } else {
            _position = glyph.getPosition() + 1;
        }
        calculate();
        Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
        _lastX = _x;
    }

    public void goStartOfLine() {
        var textLayout = _bufferContext.getTextLayout();
        var position = _position;
        var line = textLayout.getPhysicalLineAt(position);
        _position = line.getStartPosition();
        calculate();
        Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
        _lastX = _x;
    }

    public void goFirstNonBlankOfLine() {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        int start = buffer.getLineStartPosition(_position);
        int end = buffer.getLineEndPosition(_position, false);
        int target = start;
        while (target < end) {
            String character = buffer.getCharacter(target);
            if (!character.equals(" ") && !character.equals("\t")) {
                break;
            }
            target++;
        }
        setPosition(target);
        _lastX = _x;
    }

    public void goWordForward(int count, boolean bigWord) {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        setPosition(buffer.nextWordPosition(_position, count, bigWord));
        _lastX = _x;
    }

    public void goWordBackward(int count, boolean bigWord) {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        setPosition(buffer.previousWordPosition(_position, count, bigWord));
        _lastX = _x;
    }

    public void goWordEnd(int count, boolean bigWord) {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        setPosition(buffer.wordEndPosition(_position, count, bigWord));
        _lastX = _x;
    }

    public void goParagraphForward(int count) {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        setPosition(buffer.paragraphForwardPosition(_position, count));
        _lastX = _x;
    }

    public void goParagraphBackward(int count) {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        setPosition(buffer.paragraphBackwardPosition(_position, count));
        _lastX = _x;
    }

    public void goSentenceForward(int count) {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        setPosition(buffer.sentenceForwardPosition(_position, count));
        _lastX = _x;
    }

    public void goSentenceBackward(int count) {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        setPosition(buffer.sentenceBackwardPosition(_position, count));
        _lastX = _x;
    }

    public boolean goMatchingBracket() {
        var buffer = Window.getInstance().getBufferContext().getBuffer();
        int position = buffer.matchingBracketPosition(_position);
        if (position < 0) {
            return false;
        }
        setPosition(position);
        _lastX = _x;
        return true;
    }

    public void setPosition(int position) {
        _position = position;
        calculate();
        _bufferContext.getBufferView().adaptViewToCursor();
    }

    /**
     * Restores a persisted position before the buffer view has a real
     * viewport.  Calling {@link #setPosition(int)} at that point treats a
     * zero-height view as off-screen and scrolls it past the cursor.
     */
    public void restorePosition(int position) {
        _position = position;
        calculate();
        _lastX = _x;
    }

    /** Recompute screen coordinates after a buffer view receives its real width. */
    public void refreshForLayout() {
        calculate();
        _lastX = _x;
    }

    public Line getPhysicalLine() {
        var textLayout = _bufferContext.getTextLayout();
        return textLayout.getPhysicalLineAt(_position);
    }

    public Line getLogicalLine() {
        var textLayout = _bufferContext.getTextLayout();
        return textLayout.getLogicalLineAt(_position);
    }

    public void goNext(Pattern pattern) {
        var str = _bufferContext.getBuffer().getString();
        var matcher = pattern.matcher(str);
        if (_position < str.length() && matcher.find(Math.max(0, _position + 1))) {
            int start = matcher.start();
            _position = start;
            calculate();
            Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
        }
        _lastX = _x;
    }

    public void goPrevious(Pattern pattern) {
        var str = _bufferContext.getBuffer().getString();
        var matcher = pattern.matcher(str);
        int last = -1;
        while (matcher.find()) {
            int start = matcher.start();
            if (start < _position) {
                last = start;
            }
        }
        if (last >= 0) {
            _position = last;
            calculate();
            Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
        }
        _lastX = _x;
    }

    public void goStartOfBuffer() {
        setPosition(0);
        calculate();
        Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
    }

    public void goEndOfBuffer() {
        setPosition(_bufferContext.getBuffer().getLength());
        calculate();
        Window.getInstance().getBufferContext().getBufferView().adaptViewToCursor();
    }

    private Point absoluteOrigin() {
        var view = _bufferContext.getBufferView();
        int x = view.getBounds().getPoint().getX() + view.getTextColumnStart();
        int y = view.getBounds().getPoint().getY();
        for (var parent = view.getParent(); parent != null; parent = parent.getParent()) {
            x += parent.getBounds().getPoint().getX();
            y += parent.getBounds().getPoint().getY();
        }
        return Point.create(x, y);
    }
}
