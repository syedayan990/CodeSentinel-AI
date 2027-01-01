import React from 'react';

export const Button = ({ label, onClick }) => (
  <button className="btn" onClick={onClick}>
    {label}
  </button>
);

export default function App() {
  const items = [{ id: 1 }];
  return (
    <div style={{ padding: 8 }}>
      <p>Don't forget {items.length} items</p>
      <Button label="Go" onClick={() => {}} />
    </div>
  );
}

const Empty = () => null;
