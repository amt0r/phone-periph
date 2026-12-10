namespace PhonePeriph.Agent.Logging;

public sealed class LogBuffer
{
    private readonly int _capacity;
    private readonly Queue<string> _lines;
    private readonly object _lock = new();

    public LogBuffer(int capacity = 2000)
    {
        if (capacity <= 0) throw new ArgumentOutOfRangeException(nameof(capacity));
        _capacity = capacity;
        _lines = new Queue<string>(capacity);
    }

    public event Action<string>? LineAdded;

    public void Append(string line)
    {
        lock (_lock)
        {
            if (_lines.Count >= _capacity)
            {
                _lines.Dequeue();
            }

            _lines.Enqueue(line);
        }

        LineAdded?.Invoke(line);
    }

    public IReadOnlyList<string> Snapshot()
    {
        lock (_lock)
        {
            return _lines.ToArray();
        }
    }
}
